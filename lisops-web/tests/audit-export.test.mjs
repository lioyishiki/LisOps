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

before(async () => {
    compiler = await createServer({
        configFile: false,
        root: fileURLToPath(new URL('..', import.meta.url)),
        logLevel: 'error',
        server: { middlewareMode: true },
        appType: 'custom'
    });
    exporter = await compiler.ssrLoadModule('/src/api/audit-export.ts');
    client = await compiler.ssrLoadModule('/src/api/client.ts');
});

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
                click() { this.clicks += 1; },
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

afterEach(() => {
    globalThis.fetch = originalFetch;
    globalThis.document = originalDocument;
    URL.createObjectURL = originalCreateObjectURL;
    URL.revokeObjectURL = originalRevokeObjectURL;
});

after(async () => { await compiler.close(); });

function auditPage() {
    return {
        items: [{
            id: 'synthetic-audit-id', occurredAt: '2026-01-01T00:00:00Z', actorId: 'synthetic-actor',
            action: 'host:create', target: 'host:synthetic-host', outcome: 'SUCCESS',
            traceId: 'a'.repeat(32), requestId: 'synthetic-request'
        }],
        total: 45, page: 2, size: 20
    };
}

function response(payload, status = 200) {
    return new Response(JSON.stringify({
        code: status === 200 ? 'OK' : 'REJECTED', message: '', data: payload,
        requestId: 'synthetic-request', traceId: 'synthetic-trace'
    }), { status, headers: { 'Content-Type': 'application/json' } });
}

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

test('unexpected sensitive export fields are rejected before creating a file', async () => {
    const page = auditPage();
    page.items[0].passwordHash = '<SYNTHETIC_NOT_A_REAL_HASH>';
    globalThis.fetch = async () => response(page);
    await assert.rejects(exporter.downloadAuditPage({ page: 2, size: 20 }), client.ContractError);
    assert.equal(files.length, 0);
    assert.equal(links.length, 0);
});

test('malformed JSON and transport failures cannot become successful downloads', async () => {
    globalThis.fetch = async () => new Response('<html>unavailable</html>');
    await assert.rejects(exporter.downloadAuditPage({ page: 1, size: 20 }), client.ContractError);
    globalThis.fetch = async () => { throw new TypeError('synthetic offline'); };
    await assert.rejects(exporter.downloadAuditPage({ page: 1, size: 20 }), client.TransportError);
    assert.equal(files.length, 0);
});
