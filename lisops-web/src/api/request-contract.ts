// 请求合同边界：复用生成的路由定义和 Ajv，实体身份从输入到传输始终保持字符串。
import { identityRequests, type RequestContract } from '../generated/identity-hosts-api';
import { matchesSchema } from './schema';

/** 按合同匹配路径段，避免非法实体输入被解释为额外路径或查询条件。 */
function pathParameters(contract: RequestContract, pathname: string): Record<string, string> | null {
  const segments = pathname.split('/');
  const template = contract.path.split('/');
  if (segments.length !== template.length) return null;
  const parameters: Record<string, string> = {};
  for (let index = 0; index < template.length; index += 1) {
    const expected = template[index]!;
    const segment = segments[index]!;
    if (expected.startsWith('{')) parameters[expected.slice(1, -1)] = decodeURIComponent(segment);
    else if (segment !== expected) return null;
  }
  return parameters;
}

/** 验证路径、查询和 JSON 中的实体字段；不转换输入、不舍入数值或删改字段。 */
export function matchesRequest(path: string, method: string, body: unknown): boolean {
  if (!path.startsWith('/') || path.startsWith('//') || path.includes('#')) return false;
  const url = new URL(path, 'https://lisops.invalid');
  for (const contract of identityRequests.filter((candidate) => candidate.method === method)) {
    const parameters = pathParameters(contract, url.pathname);
    if (!parameters) continue;
    return contract.entityParameters.every((parameter) => {
      const candidates = parameter.in === 'path' ? [parameters[parameter.name]] : url.searchParams.getAll(parameter.name);
      return candidates.length === 0 || (candidates.length === 1 && matchesSchema(parameter.schema, candidates[0]));
    }) && (!contract.body || matchesSchema(contract.body, body));
  }
  return false;
}
