// 探针能力合同回归：覆盖任务页真实选择器使用的领域读取与统一响应边界。
import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import { after, afterEach, before, test } from 'node:test';
import { fileURLToPath } from 'node:url';
import { createServer } from 'vite';

const originalFetch = globalThis.fetch;
const capabilities = ['BASIC_INFO', 'HEARTBEAT', 'METRICS', 'PROCESS_SNAPSHOT', 'LOG_WINDOW', 'TASK_EXECUTION'];
const agent = {
  id: '903556840850362368', hostId: '903556840850362369', name: '受控执行探针',
  platform: 'linux-amd64', capabilities, status: 'ONLINE',
  lastValidHeartbeatAt: '2026-11-05T06:53:04.631061Z', connectionEpoch: 1,
  disconnectReason: 'NONE', createdAt: '2026-11-05T06:52:54.298742Z', revokedAt: null
};
const probe = {
  agentId: agent.id, connectionEpoch: 1, correlationId: 'synthetic-correlation',
  receivedAt: agent.lastValidHeartbeatAt, platform: agent.platform, hostname: 'linux-probe',
  agentVersion: '0.6.0', capabilities
};
let compiler;
let api;
let client;
let schemas;

/** 通过 Vite 加载生产领域 API 与 Ajv 边界，避免测试复制校验实现。 */
before(async () => {
  compiler = await createServer({ configFile: false, root: fileURLToPath(new URL('..', import.meta.url)), logLevel: 'error', server: { middlewareMode: true, hmr: false, ws: false }, appType: 'custom' });
  api = await compiler.ssrLoadModule('/src/api/agents.ts');
  client = await compiler.ssrLoadModule('/src/api/client.ts');
  schemas = (await compiler.ssrLoadModule('/src/generated/identity-hosts-api.ts')).identitySchemas;
});
/** 恢复外部传输，不让响应替身影响其他用例。 */
afterEach(() => { globalThis.fetch = originalFetch; });
/** 关闭编译服务，测试结束后不保留端口与后台任务。 */
after(async () => { await compiler.close(); });

/** 构造标准业务信封，只替换 HTTP 响应以保留真实领域与校验链路。 */
function respond(payload) {
  return new Response(JSON.stringify({ code: 'OK', message: '', data: payload, requestId: 'synthetic-request', traceId: 'synthetic-trace' }), { headers: { 'Content-Type': 'application/json' } });
}

/** 列表、单条和挑战响应必须与探针线协议使用相同的六项有效能力。 */
test('public agent capability contracts match the existing probe wire contract', async () => {
  const envelope = JSON.parse(await readFile(new URL('../../contracts/agent/envelope-v1.schema.json', import.meta.url), 'utf8'));
  for (const name of ['Agent', 'AgentProbe'])
    assert.deepEqual(schemas[name].properties.capabilities, envelope.$defs.PROBE_RESPONSE.properties.capabilities, name);
});

/** 实际任务页声明的五项能力及完整六项能力都必须能穿过严格列表边界。 */
test('task-capable Linux agents remain selectable through the actual list API', async () => {
  for (const declared of [capabilities.filter((capability) => capability !== 'LOG_WINDOW'), capabilities]) {
    const page = { items: [{ ...agent, capabilities: declared }], total: 1, page: 1, size: 20 };
    globalThis.fetch = async (path) => {
      assert.equal(path, '/api/v1/agents?page=1&size=20&sort=name&order=asc');
      return respond(page);
    };
    assert.deepEqual(await api.listAgents({ page: 1, size: 20, sort: 'name', order: 'asc' }), page);
  }
});

/** 同一执行能力必须保留在单条资料和挑战结果，不能由前端剔除后伪装成功。 */
test('agent details and probes preserve every supported capability', async () => {
  globalThis.fetch = async (path) => {
    assert.equal(path, `/api/v1/agents/${agent.id}`);
    return respond(agent);
  };
  assert.deepEqual(await api.getAgent(agent.id), agent);
  globalThis.fetch = async (path) => {
    assert.equal(path, `/api/v1/agents/${agent.id}/probe`);
    return respond(probe);
  };
  assert.deepEqual(await api.probeAgent(agent.id), probe);
});

/** 新能力不能放宽未知能力、重复项、数量上限或响应秘密字段的拒绝策略。 */
test('agent APIs still reject unknown, duplicate, oversized and secret-bearing responses', async () => {
  const invalidCapabilities = [[...capabilities, 'ARBITRARY_SHELL'], ['HEARTBEAT', 'HEARTBEAT'], [...capabilities, 'TASK_EXECUTION']];
  const invalidAgents = invalidCapabilities.map((declared) => ({ ...agent, capabilities: declared }));
  invalidAgents.push({ ...agent, credential: '<SYNTHETIC_NOT_A_REAL_CREDENTIAL>' });
  for (const invalid of invalidAgents) {
    globalThis.fetch = async () => respond({ items: [invalid], total: 1, page: 1, size: 20 });
    await assert.rejects(api.listAgents({ page: 1, size: 20 }), client.ContractError);
    globalThis.fetch = async () => respond(invalid);
    await assert.rejects(api.getAgent(agent.id), client.ContractError);
  }
  for (const declared of invalidCapabilities) {
    globalThis.fetch = async () => respond({ ...probe, capabilities: declared });
    await assert.rejects(api.probeAgent(agent.id), client.ContractError);
  }
});
