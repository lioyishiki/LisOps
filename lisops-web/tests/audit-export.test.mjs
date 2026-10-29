// 审计导出回归测试：验证筛选分页、响应合同和临时下载资源的完整释放。
import assert from 'node:assert/strict';
import { after, afterEach, before, beforeEach, test } from 'node:test';
import { fileURLToPath } from 'node:url';
import { createServer } from 'vite';

let compiler;
let exporter;
let client;
let files;
let links;
let revoked;
const originalFetch = globalThis.fetch;
const originalDocument = globalThis.document;
const originalCreateObjectURL = URL.createObjectURL;
const originalRevokeObjectURL = URL.revokeObjectURL;

/** 加载真实审计导出和请求模块。 */
before(async () => {
    compiler = await createServer({
        configFile: false,
        root: fileURLToPath(new URL('..', import.meta.url)),
        logLevel: 'error',
        server: { middlewareMode: true, hmr: false, ws: false },
        appType: 'custom'
    });
    exporter = await compiler.ssrLoadModule('/src/api/audit-export.ts');
    client = await compiler.ssrLoadModule('/src/api/client.ts');
});

/** 替换下载资源 API，记录创建、点击及回收行为。 */
beforeEach(() => {
    files = [];
    links = [];
    revoked = [];
    client.bindSessionExpiry(() => {});
    globalThis.document = {
        createElement: (tag) => {
            assert.equal(tag, 'a');
            const link = {
                clicks: 0, removed: false,
                /** 记录合成下载链接点击次数。 */
                click() { this.clicks += 1; },
                /** 记录合成下载链接已移除。 */
                remove() { this.removed = true; }
            };
            links.push(link);
            return link;
        },
        body: { append: (link) => { link.appended = true; } }
    };
    URL.createObjectURL = (file) => {
        files.push(file);
        return 'blob:synthetic-audit-download';
    };
    URL.revokeObjectURL = (url) => { revoked.push(url); };
});

/** 恢复 fetch、文档和 Blob URL API，避免测试状态泄漏。 */
afterEach(() => {
    globalThis.fetch = originalFetch;
    globalThis.document = originalDocument;
    URL.createObjectURL = originalCreateObjectURL;
    URL.revokeObjectURL = originalRevokeObjectURL;
});

/** 释放 Vite 服务器资源。 */
after(async () => { await compiler.close(); });

/** 创建符合审计合同的独立分页样本。 */
function auditPage() {
    return {
        items: [{
            id: '11111111-1111-4111-8111-111111111111', occurredAt: '2026-01-01T00:00:00Z', actorId: '22222222-2222-4222-8222-222222222222',
            action: 'host:create', target: 'host:synthetic-host', outcome: 'SUCCESS',
            traceId: 'a'.repeat(32), requestId: 'synthetic-request'
        }],
        total: 45, page: 2, size: 20
    };
}

/** 构造标准响应信封，允许用例指定成功或拒绝状态。 */
function response(payload, status = 200) {
    return new Response(JSON.stringify({
        code: status === 200 ? 'OK' : 'REJECTED', message: '', data: payload,
        requestId: 'synthetic-request', traceId: 'synthetic-trace'
    }), { status, headers: { 'Content-Type': 'application/json' } });
}

/** 确认导出使用校验后的筛选页、固定安全文件名，并回收链接和 Blob URL。 */
test('exports the validated selected page with filters and no credential material in the filename', async () => {
    const page = auditPage();
    globalThis.fetch = async (path, options) => {
        const url = new URL(path, 'https://example.invalid');
        assert.equal(url.pathname, '/api/v1/audit-events/export');
        assert.equal(url.searchParams.get('page'), '2');
        assert.equal(url.searchParams.get('size'), '20');
        assert.equal(url.searchParams.get('action'), 'host:create');
        assert.equal(url.searchParams.has('actorId'), false);
        assert.equal(options.credentials, 'include');
        assert.equal(options.cache, 'no-store');
        assert.equal(options.method, 'GET');
        assert.equal(options.headers['X-CSRF-Token'], undefined);
        return response(page);
    };
    await exporter.downloadAuditPage({ page: 2, size: 20, action: 'host:create', actorId: '' });
    assert.equal(files.length, 1);
    assert.equal(files[0].type, 'application/json');
    assert.deepEqual(JSON.parse(await files[0].text()), page);
    assert.equal(links[0].download, 'lisops-audit-events.json');
    assert.equal(links[0].clicks, 1);
    assert.equal(links[0].appended, true);
    assert.equal(links[0].removed, true);
    assert.deepEqual(revoked, ['blob:synthetic-audit-download']);
});

/** 确认 401 和 403 不创建下载，且保持统一会话与错误处理。 */
test('401 and 403 do not create a download and retain the standard session/error behavior', async () => {
    let expirations = 0;
    client.bindSessionExpiry(() => { expirations += 1; });
    for (const status of [403, 401]) {
        globalThis.fetch = async () => response(null, status);
        await assert.rejects(exporter.downloadAuditPage({ page: 1, size: 20 }),
            (failure) => failure instanceof client.ApiError && failure.status === status);
        assert.equal(expirations, status === 401 ? 1 : 0);
    }
    assert.equal(files.length, 0);
    assert.equal(links.length, 0);
});

/** 确认带额外敏感字段的导出响应在创建文件前被拒绝。 */
test('unexpected sensitive export fields are rejected before creating a file', async () => {
    const page = auditPage();
    page.items[0].passwordHash = '<SYNTHETIC_NOT_A_REAL_HASH>';
    globalThis.fetch = async () => response(page);
    await assert.rejects(exporter.downloadAuditPage({ page: 2, size: 20 }), client.ContractError);
    assert.equal(files.length, 0);
    assert.equal(links.length, 0);
});

/** 确认 JSON 解析和传输失败不能被当作成功下载。 */
test('malformed JSON and transport failures cannot become successful downloads', async () => {
    globalThis.fetch = async () => new Response('<html>unavailable</html>');
    await assert.rejects(exporter.downloadAuditPage({ page: 1, size: 20 }), client.ContractError);
    globalThis.fetch = async () => { throw new TypeError('synthetic offline'); };
    await assert.rejects(exporter.downloadAuditPage({ page: 1, size: 20 }), client.TransportError);
    assert.equal(files.length, 0);
});
