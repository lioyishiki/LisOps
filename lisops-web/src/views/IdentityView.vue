<script setup lang="ts">
// 身份管理入口：维护用户、角色和密码，变更后重新读取当前会话权限。
import { onMounted, ref, shallowRef } from 'vue';
import { request } from '../api/client';
import DialogPanel from '../components/DialogPanel.vue';
import OperationFeedback from '../components/OperationFeedback.vue';
import RoleEditor from '../components/RoleEditor.vue';
import UserEditor from '../components/UserEditor.vue';
import { useOperation } from '../composables/operation';
import { useSession } from '../composables/session';
import type { Role, User } from '../generated/identity-hosts-api';

const { restoreSession, can } = useSession();
const { pending, failure, success, execute } = useOperation();
const users = ref<User[]>([]);
const roles = ref<Role[]>([]);
const permissions = ref<string[]>([]);
const tab = ref<'users' | 'roles'>('users');
const userEditor = shallowRef<{ user: User | null } | null>(null);
const roleEditor = shallowRef<{ role: Role | null } | null>(null);
const deleteTarget = shallowRef<{ kind: 'users' | 'roles'; id: string; name: string } | null>(null);
const resetTarget = shallowRef<User | null>(null);
const newPassword = ref('');

/** 并行读取身份管理所需的用户、角色和可用动作集合。 */
async function loadIdentity(): Promise<void> {
  [users.value, roles.value, permissions.value] = await Promise.all([
    request('/users', 'Users'),
    request('/roles', 'Roles'),
    request('/permissions', 'Permissions')
  ]);
}
onMounted(() => execute(loadIdentity));

/** 先恢复当前会话权限，仍有管理权限时才重新读取身份列表。 */
async function refreshAfterIdentityChange(): Promise<void> {
  await restoreSession();
  if (can('identity:manage')) await loadIdentity();
}

/** 关闭身份编辑框并根据最新权限刷新管理页面。 */
function savedIdentity(): void {
  userEditor.value = null;
  roleEditor.value = null;
  void execute(async () => {
    await refreshAfterIdentityChange();
    success.value = '身份与权限变更已保存。';
  });
}

/** 删除确认的用户或角色，并重新读取当前会话权限与可见列表。 */
function deleteIdentity(): void {
  const target = deleteTarget.value;
  if (!target) return;
  void execute(async () => {
    await request(`/${target.kind}/${target.id}`, 'NullResult', { method: 'DELETE' });
    deleteTarget.value = null;
    await refreshAfterIdentityChange();
    success.value = '已删除选定对象。';
  });
}

/** 重置目标用户密码，任何请求结果均清除输入，并重新确认当前会话。 */
function resetPassword(): void {
  const user = resetTarget.value;
  if (!user) return;
  void execute(async () => {
    try {
      await request(`/users/${user.id}/password`, 'NullResult', {
        method: 'POST',
        body: { password: newPassword.value }
      });
    } finally {
      newPassword.value = '';
    }
    resetTarget.value = null;
    await restoreSession();
    success.value = '密码已重置，该用户的已有会话已失效。';
  });
}

/** 为选定用户打开空密码表单，避免携带上次输入。 */
function openPasswordReset(user: User): void {
  newPassword.value = '';
  failure.value = null;
  resetTarget.value = user;
}

/** 清除待提交密码并关闭重置表单。 */
function closePasswordReset(): void {
  newPassword.value = '';
  resetTarget.value = null;
}

/** 将用户角色 ID 转成可见角色名称，未分配时给出明确提示。 */
function roleNames(user: User): string {
  return (
    user.roleIds
      .map((roleId) => roles.value.find((role) => role.id === roleId)?.name ?? roleId)
      .join('、') || '未分配'
  );
}
</script>

<template>
  <section>
    <header class="page-heading">
      <div>
        <p class="eyebrow">IDENTITY & ACCESS</p>
        <h1>用户与角色</h1>
        <p class="muted">角色授予功能动作，主机授权限定资源范围，两者共同生效。</p>
      </div>
      <button
        class="primary"
        type="button"
        @click="tab === 'users' ? (userEditor = { user: null }) : (roleEditor = { role: null })"
      >
        ＋ {{ tab === 'users' ? '新建用户' : '新建角色' }}
      </button>
    </header>
    <div class="card">
      <div class="panel-heading">
        <div class="tabs" aria-label="身份管理类别">
          <button type="button" :class="{ active: tab === 'users' }" @click="tab = 'users'">
            用户</button
          ><button type="button" :class="{ active: tab === 'roles' }" @click="tab = 'roles'">
            角色与权限
          </button>
        </div>
        <button type="button" :disabled="pending" @click="execute(loadIdentity)">刷新</button>
      </div>
      <OperationFeedback :failure="failure" :success="success" />
      <div class="table-scroll">
        <table v-if="tab === 'users'">
          <thead>
            <tr>
              <th>用户名</th>
              <th>状态</th>
              <th>角色</th>
              <th>创建时间</th>
              <th>操作</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="user in users" :key="user.id">
              <td>
                <strong>{{ user.username }}</strong
                ><small class="muted mono">{{ user.id }}</small>
              </td>
              <td>
                <span class="status-pill" :class="{ disabled: !user.enabled }">{{
                  user.enabled ? '启用' : '禁用'
                }}</span>
              </td>
              <td>{{ roleNames(user) }}</td>
              <td>{{ new Date(user.createdAt).toLocaleString() }}</td>
              <td>
                <div class="row-actions">
                  <button type="button" @click="userEditor = { user }">编辑</button
                  ><button type="button" @click="openPasswordReset(user)">重置密码</button
                  ><button
                    class="danger-link"
                    type="button"
                    @click="deleteTarget = { kind: 'users', id: user.id, name: user.username }"
                  >
                    删除
                  </button>
                </div>
              </td>
            </tr>
            <tr v-if="!pending && !failure && !users.length">
              <td colspan="5" class="empty-cell">暂无用户</td>
            </tr>
          </tbody>
        </table>
        <table v-else>
          <thead>
            <tr>
              <th>角色</th>
              <th>编码</th>
              <th>功能动作</th>
              <th>操作</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="role in roles" :key="role.id">
              <td>
                <strong>{{ role.name }}</strong
                ><small v-if="role.builtin" class="muted">内置角色</small>
              </td>
              <td class="mono">{{ role.code }}</td>
              <td>
                <div class="tag-list">
                  <span v-for="action in role.actions" :key="action" class="action-tag">{{
                    action
                  }}</span
                  ><span v-if="!role.actions.length" class="muted">未分配动作</span>
                </div>
              </td>
              <td>
                <div class="row-actions">
                  <button type="button" @click="roleEditor = { role }">编辑</button
                  ><button
                    v-if="!role.builtin"
                    class="danger-link"
                    type="button"
                    @click="deleteTarget = { kind: 'roles', id: role.id, name: role.name }"
                  >
                    删除
                  </button>
                </div>
              </td>
            </tr>
            <tr v-if="!pending && !failure && !roles.length">
              <td colspan="4" class="empty-cell">暂无角色</td>
            </tr>
          </tbody>
        </table>
      </div>
    </div>
    <UserEditor
      v-if="userEditor"
      :user="userEditor.user"
      :roles="roles"
      @close="userEditor = null"
      @saved="savedIdentity"
    />
    <RoleEditor
      v-if="roleEditor"
      :role="roleEditor.role"
      :permissions="permissions"
      @close="roleEditor = null"
      @saved="savedIdentity"
    />
    <DialogPanel
      v-if="deleteTarget"
      title="删除身份对象"
      :busy="pending"
      @close="deleteTarget = null"
      ><p>
        确认删除{{ deleteTarget.kind === 'users' ? '用户' : '角色' }}「{{
          deleteTarget.name
        }}」？相关会话与授权将由服务端处理。
      </p>
      <OperationFeedback :failure="failure" />
      <div class="form-actions">
        <button type="button" :disabled="pending" @click="deleteTarget = null">取消</button
        ><button class="danger-button" type="button" :disabled="pending" @click="deleteIdentity">
          确认删除
        </button>
      </div></DialogPanel
    >
    <DialogPanel
      v-if="resetTarget"
      :title="`重置 ${resetTarget.username} 的密码`"
      :busy="pending"
      @close="closePasswordReset"
      ><form class="form-stack" @submit.prevent="resetPassword">
        <label
          >新密码<input
            v-model="newPassword"
            type="password"
            required
            minlength="12"
            maxlength="256"
            autocomplete="new-password"
        /></label>
        <p class="muted">12–128 个 Unicode 字符，UTF-8 最多 512 字节。重置后已有会话立即失效。</p>
        <OperationFeedback :failure="failure" />
        <div class="form-actions">
          <button type="button" :disabled="pending" @click="closePasswordReset">取消</button
          ><button class="primary" type="submit" :disabled="pending">确认重置</button>
        </div>
      </form></DialogPanel
    >
  </section>
</template>
