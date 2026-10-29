// 浏览器请求边界回归测试：验证会话、CSRF、响应合同和失败状态处理。
import assert from 'node:assert/strict';
import { after, afterEach, before, beforeEach, test } from 'node:test';
import { fileURLToPath } from 'node:url';
import { createServer } from 'vite';

let compiler;
let client;
const originalFetch = globalThis.fetch;

/** 通过 Vite 加载真实请求模块，避免测试重写生产逻辑。 */
before(async () => {
    compiler = await createServer({
        configFile: false,
        root: fileURLToPath(new URL('..', import.meta.url)),
        logLevel: 'error',
        server: { middlewareMode: true, hmr: false, ws: false },
        appType: 'custom'
    });
    client = await compiler.ssrLoadModule('/src/api/client.ts');
});

/** 为每个用例清空 CSRF 和会话失效监听器。 */
beforeEach(() => {
    client.setCsrfToken('');
    client.bindSessionExpiry(() => {});
});
/** 恢复原始 fetch，避免替身影响其它用例。 */
afterEach(() => {
    globalThis.fetch = originalFetch;
});
/** 关闭 Vite 服务器并释放监听资源。 */
after(async () => {
    await compiler.close();
});

/** 构造带标准信封与状态码的合成 JSON 响应。 */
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

/** 确认写请求携带 Cookie 和仅存内存的 CSRF 请求头。 */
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

/** 确认读请求不通过 URL 或请求头发送 CSRF 令牌。 */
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

/** 确认 401 清除身份，而 403 和冲突响应保留当前会话。 */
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

/** 确认凭证元数据不能夹带可重复读取的秘密字段。 */
test('credential metadata rejects an unexpected reusable secret field', async () => {
    const metadata = {
        id: '11111111-1111-4111-8111-111111111111',
        hostId: '22222222-2222-4222-8222-222222222222',
        status: 'ISSUED',
        issuedBy: '33333333-3333-4333-8333-333333333333',
        issuedAt: '2026-01-01T00:00:00Z',
        expiresAt: '2026-01-01T00:10:00Z',
        consumedAt: null,
        revokedAt: null,
        secret: '<SYNTHETIC_NOT_A_REAL_CREDENTIAL>'
    };
    const { secret, ...validMetadata } = metadata;
    globalThis.fetch = async () => response(validMetadata);
    assert.deepEqual(await client.request('/hosts/synthetic/registration-credentials/synthetic', 'CredentialMetadata'), validMetadata);
    assert.ok(secret);
    globalThis.fetch = async () => response(metadata);
    await assert.rejects(
        client.request('/hosts/synthetic/registration-credentials/synthetic', 'CredentialMetadata'),
        client.ContractError
    );
});

/** 确认结构错误的集合响应明确失败。 */
test('malformed collection responses fail explicitly', async () => {
    globalThis.fetch = async () => response({ items: [], total: '5', page: 1, size: 20 });
    await assert.rejects(client.request('/hosts', 'HostPage'), client.ContractError);
});

/** 确认非 JSON 和网络故障不会伪装成成功的空列表。 */
test('non-JSON responses and network failures do not become empty successful lists', async () => {
    globalThis.fetch = async () => new Response('<html>unavailable</html>');
    await assert.rejects(client.request('/hosts', 'HostPage'), client.ContractError);
    globalThis.fetch = async () => {
        throw new TypeError('synthetic unavailable transport');
    };
    await assert.rejects(client.request('/hosts', 'HostPage'), client.TransportError);
});
