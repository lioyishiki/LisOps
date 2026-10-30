// 合同校验边界：交给 Ajv 执行完整 JSON Schema，禁止转换或删改服务端响应。
import Ajv2020 from 'ajv/dist/2020';
import addFormats from 'ajv-formats';
import type { AnySchemaObject, ValidateFunction } from 'ajv';
import { identitySchemas, type SchemaNode } from '../generated/identity-hosts-api';

const ajv = new Ajv2020({
  strict: false,
  strictNumbers: true,
  coerceTypes: false,
  useDefaults: false,
  removeAdditional: false
});
addFormats(ajv);
// 安全整数沿用既有边界，用标准数值范围表达，不自建验证引擎。
const schemas = withSafeIntegerBounds(identitySchemas);
const schemaId = 'urn:lisops:identity-hosts';
ajv.addSchema({ $id: schemaId, components: { schemas } });
const validators = new WeakMap<SchemaNode, ValidateFunction>();
Object.entries(identitySchemas).forEach(([name, schema]) => {
  validators.set(schema, ajv.getSchema(`${schemaId}#/components/schemas/${name}`)!);
});

/** API 整数必须在 JavaScript 可精确表达范围内，现有更严格上下界继续生效。 */
function withSafeIntegerBounds(schema: SchemaNode): SchemaNode {
  return JSON.parse(
    JSON.stringify(schema, (_name, node) =>
      node && typeof node === 'object' && node.type === 'integer'
        ? {
            ...node,
            minimum: Math.max(node.minimum ?? -Number.MAX_SAFE_INTEGER, -Number.MAX_SAFE_INTEGER),
            maximum: Math.min(node.maximum ?? Number.MAX_SAFE_INTEGER, Number.MAX_SAFE_INTEGER)
          }
        : node
    )
  );
}

/** 完整验证合同关键字；不泄露字段值或底层校验诊断。 */
export function matchesSchema(schema: SchemaNode | undefined, payload: unknown): boolean {
  if (!schema) return false;
  let validate = validators.get(schema);
  if (!validate) {
    validate = ajv.compile({
      ...withSafeIntegerBounds(schema),
      components: { schemas }
    } as AnySchemaObject);
    validators.set(schema, validate);
  }
  return validate(payload) === true;
}
