import assert from 'node:assert/strict';
import { after, afterEach, before, beforeEach, test } from 'node:test';
import { fileURLToPath } from 'node:url';
import { createServer } from 'vite';

let compiler;
let client;
const originalFetch = globalThis.fetch;

before(async () => {
    compiler = await createServer({
        configFile: false,
        root: fileURLToPath(new URL('..', import.meta.url)),
        logLevel: 'error',
        server: { middlewareMode: true },
        appType: 'custom'
    });
    client = await compiler.ssrLoadModule('/src/api/client.ts');
});

beforeEach(() => {
    client.setCsrfToken('');
    client.bindSessionExpiry(() => {});
});
afterEach(() => {
    globalThis.fetch = originalFetch;
});
after(async () => {
    await compiler.close();
});

function response(payload, status = 200) {
    return new Response(
        JSON.stringify({
            code: status === 200 ? 'OK' : 'REJECTED',
            message: '',
            data: payload,
            requestId: 'synthetic-request',
            traceId: 'synthetic-trace'
        }),
        {
            status,
            headers: { 'Content-Type': 'application/json' }
        }
    );
}

test('mutations use Cookie credentials and an in-memory CSRF header', async () => {
    client.setCsrfToken('synthetic-csrf-for-transport-test');
    globalThis.fetch = async (path, options) => {
        assert.equal(path, '/api/v1/auth/logout');
        assert.equal(options.credentials, 'include');
        assert.equal(options.cache, 'no-store');
        assert.equal(options.headers['X-CSRF-Token'], 'synthetic-csrf-for-transport-test');
        assert.equal(options.headers['Content-Type'], 'application/json');
        return response(null);
    };
    assert.equal(
        await client.request('/auth/logout', 'NullResult', { method: 'POST', body: {} }),
        null
    );
});

test('reads do not send a CSRF token through URL or headers', async () => {
    client.setCsrfToken('synthetic-csrf-for-transport-test');
    globalThis.fetch = async (path, options) => {
        assert.equal(path, '/api/v1/permissions');
        assert.equal(options.headers['X-CSRF-Token'], undefined);
        assert.equal(options.body, undefined);
        return response(['host:read']);
    };
    assert.deepEqual(await client.request('/permissions', 'Permissions'), ['host:read']);
});

test('401 expires local identity; 403 and 409 preserve the current identity', async () => {
    let expirations = 0;
    client.bindSessionExpiry(() => {
        expirations += 1;
    });
    for (const status of [403, 409, 401]) {
        globalThis.fetch = async () => response(null, status);
        await assert.rejects(
            client.request('/hosts', 'HostPage'),
            (failure) => failure instanceof client.ApiError && failure.status === status
        );
        assert.equal(expirations, status === 401 ? 1 : 0);
    }
});

test('credential metadata rejects an unexpected reusable secret field', async () => {
    const metadata = {
        id: 'synthetic-id',
        hostId: 'synthetic-host',
        status: 'ISSUED',
        issuedBy: 'synthetic-user',
        issuedAt: '2026-01-01T00:00:00Z',
        expiresAt: '2026-01-01T00:10:00Z',
        consumedAt: null,
        revokedAt: null,
        secret: '<SYNTHETIC_NOT_A_REAL_CREDENTIAL>'
    };
    globalThis.fetch = async () => response(metadata);
    await assert.rejects(
        client.request('/hosts/synthetic/registration-credentials/synthetic', 'CredentialMetadata'),
        client.ContractError
    );
});

test('malformed collection responses fail explicitly', async () => {
    globalThis.fetch = async () => response({ items: [], total: '5', page: 1, size: 20 });
    await assert.rejects(client.request('/hosts', 'HostPage'), client.ContractError);
});

test('non-JSON responses and network failures do not become empty successful lists', async () => {
    globalThis.fetch = async () => new Response('<html>unavailable</html>');
    await assert.rejects(client.request('/hosts', 'HostPage'), client.ContractError);
    globalThis.fetch = async () => {
        throw new TypeError('synthetic unavailable transport');
    };
    await assert.rejects(client.request('/hosts', 'HostPage'), client.TransportError);
});
