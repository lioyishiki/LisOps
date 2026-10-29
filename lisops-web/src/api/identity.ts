// 身份管理接口：用户、角色与动作集合只负责协议映射，会话刷新由页面编排。
import { request } from './client';
import type { CreateRole, CreateUser, Permissions, ResetPassword, Role, Roles, UpdateRole, UpdateUser, User, Users } from '../generated/identity-hosts-api';

/** 读取管理权限允许访问的用户集合。 */
export function listUsers(): Promise<Users> {
  return request('/users', 'Users');
}

/** 读取角色集合，供编辑与授权主体选择共用。 */
export function listRoles(): Promise<Roles> {
  return request('/roles', 'Roles');
}

/** 读取服务端认可的动作名，避免客户端自行扩充权限。 */
export function listPermissions(): Promise<Permissions> {
  return request('/permissions', 'Permissions');
}

/** 创建用户，密码仅参与本次请求。 */
export function createUser(user: CreateUser): Promise<User> {
  return request('/users', 'User', { method: 'POST', body: user });
}

/** 更新启用状态与角色，用户名保持创建时的身份。 */
export function updateUser(userId: string, user: UpdateUser): Promise<User> {
  return request(`/users/${encodeURIComponent(userId)}`, 'User', { method: 'PATCH', body: user });
}

/** 删除指定用户，受影响会话由服务端撤销。 */
export function deleteUser(userId: string): Promise<null> {
  return request(`/users/${encodeURIComponent(userId)}`, 'NullResult', { method: 'DELETE' });
}

/** 重置密码后由调用方清除表单并重新确认会话。 */
export function resetUserPassword(userId: string, password: ResetPassword): Promise<null> {
  return request(`/users/${encodeURIComponent(userId)}/password`, 'NullResult', { method: 'POST', body: password });
}

/** 创建角色并提交明确的动作集合。 */
export function createRole(role: CreateRole): Promise<Role> {
  return request('/roles', 'Role', { method: 'POST', body: role });
}

/** 更新名称和动作，角色编码不随编辑变化。 */
export function updateRole(roleId: string, role: UpdateRole): Promise<Role> {
  return request(`/roles/${encodeURIComponent(roleId)}`, 'Role', { method: 'PUT', body: role });
}

/** 删除指定角色，内置角色限制仍由服务端执行。 */
export function deleteRole(roleId: string): Promise<null> {
  return request(`/roles/${encodeURIComponent(roleId)}`, 'NullResult', { method: 'DELETE' });
}
