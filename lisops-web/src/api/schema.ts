import { identitySchemas, type SchemaNode } from '../generated/identity-hosts-api';

function matchesObject(schema: SchemaNode, payload: Record<string, unknown>): boolean {
  const properties = schema.properties ?? {};
  if (schema.required?.some((property) => !(property in payload))) return false;
  if (
    schema.additionalProperties === false &&
    Object.keys(payload).some((property) => !(property in properties))
  )
    return false;
  return Object.entries(payload).every(([property, field]) =>
    matchesSchema(properties[property], field)
  );
}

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
  if (schema.type === 'null') return payload === null;
  return typeof payload === schema.type;
}

export function matchesSchema(schema: SchemaNode | undefined, payload: unknown): boolean {
  if (!schema) return false;
  if (schema.$ref) return matchesSchema(identitySchemas[schema.$ref.split('/').pop()!], payload);
  if (schema.anyOf) return schema.anyOf.some((option) => matchesSchema(option, payload));
  if (schema.enum && !schema.enum.includes(payload)) return false;
  return matchesType(schema, payload);
}
