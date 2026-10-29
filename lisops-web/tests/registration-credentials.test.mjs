// 一次性注册凭证回归测试：验证页面与资产切换后旧异步响应不会重新展示秘密。
import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import { after, afterEach, before, beforeEach, test } from 'node:test';
import { fileURLToPath } from 'node:url';
import { compileScript, parse } from '@vue/compiler-sfc';
import ts from 'typescript';
import * as vue from 'vue';
import { createServer } from 'vite';
import { apiModuleFactory } from './api-module.mjs';

let compiler;
let operation;
let client;
let credentialsApi;
let componentScript;
let dialog;
const originalDocument = globalThis.document;
const originalWindow = globalThis.window;

/** 编译真实凭证组件脚本，加载操作状态和请求实现。 */
before(async () => {
    compiler = await createServer({
        configFile: false,
        root: fileURLToPath(new URL('..', import.meta.url)),
        logLevel: 'error',
        server: { middlewareMode: true, hmr: false, ws: false },
        appType: 'custom'
    });
    operation = await compiler.ssrLoadModule('/src/composables/operation.ts');
    client = await compiler.ssrLoadModule('/src/api/client.ts');
    credentialsApi = await apiModuleFactory(new URL('../src/api/credentials.ts', import.meta.url), client);
    const filename = fileURLToPath(new URL('../src/components/RegistrationCredentials.vue', import.meta.url));
    const source = await readFile(filename, 'utf8');
    const { descriptor } = parse(source, { filename });
    const script = compileScript(descriptor, { id: 'registration-credential-regression' });
    componentScript = ts.transpileModule(script.content, {
        compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 }
    }).outputText;
});

/** 为每个用例创建独立的文档与窗口事件源。 */
beforeEach(() => {
    globalThis.document = Object.assign(new EventTarget(), { hidden: false });
    globalThis.window = new EventTarget();
});
/** 卸载对话框并恢复原始浏览器环境。 */
afterEach(() => {
    dialog?.unmount();
    dialog = undefined;
    globalThis.document = originalDocument;
    globalThis.window = originalWindow;
});
/** 关闭组件编译服务器。 */
after(async () => {
    await compiler.close();
});

/** 创建指定标识的合成主机资产。 */
function host(id = 'synthetic-host') {
    return {
        id, identifier: id, name: id, address: 'example.invalid', description: '',
        platform: 'LINUX', groupId: null, registrationStatus: 'UNREGISTERED',
        createdAt: '2026-01-01T00:00:00Z', updatedAt: '2026-01-01T00:00:00Z', version: 0
    };
}

/** 创建签发结果样本，秘密只用于验证展示生命周期。 */
function issuedCredential() {
    return {
        metadata: {
            id: 'synthetic-credential', hostId: 'synthetic-host', status: 'ISSUED',
            issuedBy: 'synthetic-user', issuedAt: '2026-01-01T00:00:00Z',
            expiresAt: '2026-01-01T00:10:00Z', consumedAt: null, revokedAt: null
        },
        secret: '<SYNTHETIC_NOT_A_REAL_CREDENTIAL>'
    };
}

/** 将可控请求替身注入真实凭证组件，其余逻辑仍使用项目实现。 */
function componentWithTransport(request) {
    const imports = {
        vue,
        '../api/credentials': credentialsApi(request),
        '../composables/operation': operation,
        '../composables/session': { useSession: () => ({ can: () => true }) }
    };
    const module = { exports: {} };
    /** 解析组件允许的模块依赖，拒绝意外导入。 */
    const requireModule = (specifier) => {
        if (specifier.endsWith('.vue')) return {};
        assert.ok(specifier in imports, `Unexpected component import: ${specifier}`);
        return imports[specifier];
    };
    new Function('require', 'module', 'exports', componentScript)(requireModule, module, module.exports);
    return { ...module.exports.default, render: () => null };
}

/** 挂载真实凭证组件，提供可延迟完成的签发响应。 */
function mountDialog() {
    let resolveIssuance;
    const issuanceResponse = new Promise((resolve) => { resolveIssuance = resolve; });
    const requests = [];
    const component = componentWithTransport(async (path, schema, options) => {
        requests.push({ path, schema, options });
        if (schema === 'IssuedCredential') return issuanceResponse;
        assert.equal(schema, 'CredentialPage');
        return { items: [], total: 0, page: 1, size: 10 };
    });
    const currentHost = vue.shallowRef(host());
    const componentRef = vue.shallowRef(null);
    const renderer = vue.createRenderer({
        createComment: () => ({}), insert: () => {}, remove: () => {},
        parentNode: () => null, nextSibling: () => null
    });
    const app = renderer.createApp({
        render: () => vue.h(component, { host: currentHost.value, ref: componentRef })
    });
    app.mount({});
    const state = componentRef.value.$.setupState;
    return { state, currentHost, requests, resolveIssuance, unmount: () => app.unmount() };
}

/** 等待请求续体和 Vue 状态更新完成。 */
async function settleOperation() {
    await new Promise((resolve) => setImmediate(resolve));
    await vue.nextTick();
}

/** 模拟文档隐藏并触发实际可见性监听器。 */
function hideDocument() {
    document.hidden = true;
    document.dispatchEvent(new Event('visibilitychange'));
}

/** 模拟文档恢复可见并触发实际监听器。 */
function showDocument() {
    document.hidden = false;
    document.dispatchEvent(new Event('visibilitychange'));
}

for (const invalidation of ['hidden', 'pagehide', 'unmount']) {
    /** 确认隐藏、离开或卸载后完成的签发请求不能恢复秘密。 */
    test(`delayed issuance cannot restore the secret after ${invalidation}`, async () => {
        dialog = mountDialog();
        await settleOperation();
        dialog.state.issueCredential();
        assert.equal(dialog.state.pending, true);
        if (invalidation === 'hidden') hideDocument();
        if (invalidation === 'pagehide') window.dispatchEvent(new Event('pagehide'));
        if (invalidation === 'unmount') dialog.unmount();
        dialog.resolveIssuance(issuedCredential());
        await settleOperation();
        assert.equal(dialog.state.issued, null);
        assert.equal(dialog.state.pending, false);
        assert.equal(dialog.requests.filter((request) => request.schema === 'IssuedCredential').length, 1);
        if (invalidation === 'unmount') dialog = undefined;
    });
}

/** 确认先隐藏再恢复可见仍无法使旧签发响应重新有效。 */
test('hiding then showing before issuance resolves keeps the old response invalid', async () => {
    dialog = mountDialog();
    await settleOperation();
    dialog.state.issueCredential();
    hideDocument();
    showDocument();
    dialog.resolveIssuance(issuedCredential());
    await settleOperation();
    assert.equal(dialog.state.issued, null);
});

/** 确认可见时仅展示本次秘密，隐藏后永久清除。 */
test('a visible response is displayed once and hiding clears it permanently', async () => {
    dialog = mountDialog();
    await settleOperation();
    dialog.state.issueCredential();
    const credential = issuedCredential();
    dialog.resolveIssuance(credential);
    await settleOperation();
    assert.equal(dialog.state.issued, credential);
    hideDocument();
    assert.equal(dialog.state.issued, null);
    showDocument();
    assert.equal(dialog.state.issued, null);
});

/** 确认主机切换使待完成的秘密失效，即使又切回原主机。 */
test('a host change invalidates its pending secret even when the original host returns', async () => {
    dialog = mountDialog();
    await settleOperation();
    dialog.state.issueCredential();
    dialog.currentHost.value = host('different-synthetic-host');
    await vue.nextTick();
    dialog.currentHost.value = host();
    await vue.nextTick();
    dialog.resolveIssuance(issuedCredential());
    await settleOperation();
    assert.equal(dialog.state.issued, null);
});
