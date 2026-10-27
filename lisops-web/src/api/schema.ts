// 响应结构校验器：使用生成的合同检查外部数据，避免未经校验的数据进入页面状态。
import { identitySchemas, type SchemaNode } from '../generated/identity-hosts-api';

/** 检查对象的必填字段和额外字段策略，再递归验证每个已返回属性。 */
function matchesObject(schema: SchemaNode, payload: Record<string, unknown>): boolean {
  const properties = schema.properties ?? {};
  if (schema.required?.some((property) => !(property in payload))) return false;
  if (
    schema.additionalProperties === false &&
    Object.keys(payload).some((property) => !(property in properties))
  )
    return false;
  return Object.entries(payload).every(([property, field]) =>
    matchesSchema(properties[property] ?? (typeof schema.additionalProperties === 'object' ? schema.additionalProperties : undefined), field)
  );
}

/** 校验合同支持的基础类型和集合元素，整数必须落在 JavaScript 安全范围内。 */
function matchesType(schema: SchemaNode, payload: unknown): boolean {
  if (schema.type === 'array')
    return (
      Array.isArray(payload) && payload.every((element) => matchesSchema(schema.items, element))
    );
  if (schema.type === 'object')
    return (
      typeof payload === 'object' &&
      payload !== null &&
      !Array.isArray(payload) &&
      matchesObject(schema, payload as Record<string, unknown>)
    );
  if (schema.type === 'integer')
    return typeof payload === 'number' && Number.isSafeInteger(payload);
  if (schema.type === 'number') return typeof payload === 'number' && Number.isFinite(payload);
  if (schema.type === 'null') return payload === null;
  return typeof payload === schema.type;
}

/** 解析本地 schema 引用、联合类型和枚举约束，再检查实际数据类型。 */
export function matchesSchema(schema: SchemaNode | undefined, payload: unknown): boolean {
  if (!schema) return false;
  if (schema.$ref) return matchesSchema(identitySchemas[schema.$ref.split('/').pop()!], payload);
  if (schema.anyOf) return schema.anyOf.some((option) => matchesSchema(option, payload));
  if (schema.enum && !schema.enum.includes(payload)) return false;
  return matchesType(schema, payload);
}
