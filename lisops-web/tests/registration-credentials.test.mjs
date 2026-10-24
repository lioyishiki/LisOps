import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import { after, afterEach, before, beforeEach, test } from 'node:test';
import { fileURLToPath } from 'node:url';
import { compileScript, parse } from '@vue/compiler-sfc';
import ts from 'typescript';
import * as vue from 'vue';
import { createServer } from 'vite';

let compiler;
let operation;
let client;
let componentScript;
let dialog;
const originalDocument = globalThis.document;
const originalWindow = globalThis.window;

before(async () => {
    compiler = await createServer({
        configFile: false,
        root: fileURLToPath(new URL('..', import.meta.url)),
        logLevel: 'error',
        server: { middlewareMode: true },
        appType: 'custom'
    });
    operation = await compiler.ssrLoadModule('/src/composables/operation.ts');
    client = await compiler.ssrLoadModule('/src/api/client.ts');
    const filename = fileURLToPath(new URL('../src/components/RegistrationCredentials.vue', import.meta.url));
    const source = await readFile(filename, 'utf8');
    const { descriptor } = parse(source, { filename });
    const script = compileScript(descriptor, { id: 'registration-credential-regression' });
    componentScript = ts.transpileModule(script.content, {
        compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 }
    }).outputText;
});

beforeEach(() => {
    globalThis.document = Object.assign(new EventTarget(), { hidden: false });
    globalThis.window = new EventTarget();
});
afterEach(() => {
    dialog?.unmount();
    dialog = undefined;
    globalThis.document = originalDocument;
    globalThis.window = originalWindow;
});
after(async () => {
    await compiler.close();
});

function host(id = 'synthetic-host') {
    return {
        id, identifier: id, name: id, address: 'example.invalid', description: '',
        platform: 'LINUX', groupId: null, registrationStatus: 'UNREGISTERED',
        createdAt: '2026-01-01T00:00:00Z', updatedAt: '2026-01-01T00:00:00Z', version: 0
    };
}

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

function componentWithTransport(request) {
    const imports = {
        vue,
        '../api/client': { ...client, request },
        '../composables/operation': operation,
        '../composables/session': { useSession: () => ({ can: () => true }) }
    };
    const module = { exports: {} };
    const requireModule = (specifier) => {
        if (specifier.endsWith('.vue')) return {};
        assert.ok(specifier in imports, `Unexpected component import: ${specifier}`);
        return imports[specifier];
    };
    new Function('require', 'module', 'exports', componentScript)(requireModule, module, module.exports);
    return { ...module.exports.default, render: () => null };
}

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

async function settleOperation() {
    await new Promise((resolve) => setImmediate(resolve));
    await vue.nextTick();
}

function hideDocument() {
    document.hidden = true;
    document.dispatchEvent(new Event('visibilitychange'));
}

function showDocument() {
    document.hidden = false;
    document.dispatchEvent(new Event('visibilitychange'));
}

for (const invalidation of ['hidden', 'pagehide', 'unmount']) {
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
