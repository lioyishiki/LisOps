// 实体身份合同回归：标准 Ajv 在各合同入口执行相同的有符号 long 十进制边界。
import assert from 'node:assert/strict';
import { readFile, readdir } from 'node:fs/promises';
import { test } from 'node:test';
import Ajv2020 from 'ajv/dist/2020.js';
import addFormats from 'ajv-formats';

const contracts = new URL('../../contracts/', import.meta.url);
const openapi = JSON.parse(await readFile(new URL('openapi/identity-hosts-v1.openapi.json', contracts), 'utf8'));
const envelope = JSON.parse(await readFile(new URL('agent/envelope-v1.schema.json', contracts), 'utf8'));
const evidence = JSON.parse(await readFile(new URL('agent/evidence-v1.schema.json', contracts), 'utf8'));
const ajv = new Ajv2020({ strict: false, coerceTypes: false });
addFormats(ajv);
const maximum = 9223372036854775807n;

/** 正数、精度边界、long 上界及每个十进制前缀的相邻值必须一致裁决。 */
test('all entity contracts preserve canonical decimal strings through the long boundary', () => {
  const entity = openapi.components.schemas.EntityId;
  assert.deepEqual(envelope.$defs.EntityId, entity);
  assert.deepEqual(evidence.$defs.EntityId, entity);
  const validate = ajv.compile(entity);
  for (const valid of ['1', '9', '10', '9007199254740991', '9007199254740993', `${maximum - 1n}`, `${maximum}`])
    assert.equal(validate(valid), true, valid);
  for (const invalid of ['', '0', '01', '-1', '+1', ' 1', '1 ', '1\n', '1\r', '1\u2028', '１', '1.0', '1e3', `${maximum + 1n}`, '99999999999999999999', '11111111-1111-4111-8111-111111111111', 1, 9007199254740992, null])
    assert.equal(validate(invalid), false, String(invalid));
  const digits = `${maximum}`;
  for (let index = 0; index < digits.length; index += 1) {
    for (const delta of [-1, 1]) {
      const digit = Number(digits[index]) + delta;
      if (digit < 0 || digit > 9) continue;
      const candidate = digits.slice(0, index) + digit + '0'.repeat(digits.length - index - 1);
      assert.equal(validate(candidate), candidate[0] !== '0' && BigInt(candidate) <= maximum, candidate);
    }
  }
});

/** 样例覆盖每种消息；实体身份变更不能放宽随机采样和关联身份的 UUID 合同。 */
test('typed agent fixtures use decimal entities while random identities retain their contracts', async () => {
  const validate = ajv.compile(envelope);
  const directory = new URL('agent/fixtures/', contracts);
  for (const filename of await readdir(directory)) {
    if (!filename.endsWith('.json')) continue;
    const fixture = JSON.parse(await readFile(new URL(filename, directory), 'utf8'));
    assert.equal(validate(fixture), true, `${filename}: ${ajv.errorsText(validate.errors)}`);
    assert.equal(validate({ ...fixture, agentId: '22222222-2222-4222-8222-222222222222' }), false, filename);
  }
  assert.equal(openapi.components.schemas.EvidenceMetadata.properties.correlationId.format, 'uuid');
  assert.equal(openapi.components.schemas.EvidenceDocument.properties.correlationId.format, 'uuid');
  assert.deepEqual(envelope.$defs.EVIDENCE_REQUEST, evidence.$defs.EVIDENCE_REQUEST);
  assert.deepEqual(envelope.$defs.EVIDENCE_RESPONSE, evidence.$defs.EVIDENCE_RESPONSE);
});
