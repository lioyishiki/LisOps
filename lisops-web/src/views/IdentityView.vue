<script setup lang="ts">
// 身份管理入口：维护用户、角色和密码，变更后重新读取当前会话权限。
import ValidatedForm from '../components/ValidatedForm.vue';
import { onMounted, ref, shallowRef } from 'vue';
import {
  deleteRole,
  deleteUser,
  listPermissions,
  listRoles,
  listUsers,
  resetUserPassword
} from '../api/identity';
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
    listUsers(),
    listRoles(),
    listPermissions()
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
    if (target.kind === 'users') await deleteUser(target.id);
    else await deleteRole(target.id);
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
      await resetUserPassword(user.id, { password: newPassword.value });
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
      <el-button
        type="primary"
        class="primary"
        native-type="button"
        @click="tab === 'users' ? (userEditor = { user: null }) : (roleEditor = { role: null })"
      >
        ＋ {{ tab === 'users' ? '新建用户' : '新建角色' }}
      </el-button>
    </header>
    <div class="card">
      <div class="panel-heading">
        <div class="tabs" aria-label="身份管理类别">
          <el-button
            native-type="button"
            :class="{ active: tab === 'users' }"
            @click="tab = 'users'"
          >
            用户</el-button
          ><el-button
            native-type="button"
            :class="{ active: tab === 'roles' }"
            @click="tab = 'roles'"
          >
            角色与权限
          </el-button>
        </div>
        <el-button native-type="button" :disabled="pending" @click="execute(loadIdentity)"
          >刷新</el-button
        >
      </div>
      <OperationFeedback :failure="failure" :success="success" />
      <div class="table-scroll">
        <el-table v-if="tab === 'users'" :data="users">
          <!-- @vue-generic {User} -->
          <el-table-column label="用户名"
            ><template #default="{ row: user }">
              <strong>{{ user.username }}</strong
              ><small class="muted mono">{{ user.id }}</small>
            </template></el-table-column
          >
          <!-- @vue-generic {User} -->
          <el-table-column label="状态"
            ><template #default="{ row: user }">
              <span class="status-pill" :class="{ disabled: !user.enabled }">{{
                user.enabled ? '启用' : '禁用'
              }}</span>
            </template></el-table-column
          >
          <!-- @vue-generic {User} -->
          <el-table-column label="角色"
            ><template #default="{ row: user }">{{ roleNames(user) }}</template></el-table-column
          >
          <!-- @vue-generic {User} -->
          <el-table-column label="创建时间"
            ><template #default="{ row: user }">{{
              new Date(user.createdAt).toLocaleString()
            }}</template></el-table-column
          >
          <!-- @vue-generic {User} -->
          <el-table-column label="操作"
            ><template #default="{ row: user }">
              <div class="row-actions">
                <el-button native-type="button" @click="userEditor = { user }">编辑</el-button
                ><el-button native-type="button" @click="openPasswordReset(user)"
                  >重置密码</el-button
                ><el-button
                  link
                  type="danger"
                  class="danger-link"
                  native-type="button"
                  @click="deleteTarget = { kind: 'users', id: user.id, name: user.username }"
                >
                  删除
                </el-button>
              </div>
            </template></el-table-column
          >
          <template #empty
            ><span v-if="!pending &amp;&amp; !failure &amp;&amp; !users.length"
              >暂无用户</span
            ></template
          >
        </el-table>
        <el-table v-else :data="roles">
          <!-- @vue-generic {Role} -->
          <el-table-column label="角色"
            ><template #default="{ row: role }">
              <strong>{{ role.name }}</strong
              ><small v-if="role.builtin" class="muted">内置角色</small>
            </template></el-table-column
          >
          <!-- @vue-generic {Role} -->
          <el-table-column label="编码"
            ><template #default="{ row: role }"
              ><span class="mono">{{ role.code }}</span></template
            ></el-table-column
          >
          <!-- @vue-generic {Role} -->
          <el-table-column label="功能动作"
            ><template #default="{ row: role }">
              <div class="tag-list">
                <span v-for="action in role.actions" :key="action" class="action-tag">{{
                  action
                }}</span
                ><span v-if="!role.actions.length" class="muted">未分配动作</span>
              </div>
            </template></el-table-column
          >
          <!-- @vue-generic {Role} -->
          <el-table-column label="操作"
            ><template #default="{ row: role }">
              <div class="row-actions">
                <el-button native-type="button" @click="roleEditor = { role }">编辑</el-button
                ><el-button
                  link
                  type="danger"
                  v-if="!role.builtin"
                  class="danger-link"
                  native-type="button"
                  @click="deleteTarget = { kind: 'roles', id: role.id, name: role.name }"
                >
                  删除
                </el-button>
              </div>
            </template></el-table-column
          >
          <template #empty
            ><span v-if="!pending &amp;&amp; !failure &amp;&amp; !roles.length"
              >暂无角色</span
            ></template
          >
        </el-table>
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
        <el-button native-type="button" :disabled="pending" @click="deleteTarget = null"
          >取消</el-button
        ><el-button
          type="danger"
          class="danger-button"
          native-type="button"
          :disabled="pending"
          @click="deleteIdentity"
        >
          确认删除
        </el-button>
      </div></DialogPanel
    >
    <DialogPanel
      v-if="resetTarget"
      :title="`重置 ${resetTarget.username} 的密码`"
      :busy="pending"
      @close="closePasswordReset"
      ><ValidatedForm :model="{ newPassword }" class="form-stack" @submit.prevent="resetPassword">
        <el-form-item
          label="新密码"
          prop="newPassword"
          :rules="[
            { required: true, message: '请填写新密码', trigger: 'change' },
            { min: 12, message: '新密码至少12个字符', trigger: 'blur' },
            { max: 256, message: '新密码最多256个字符', trigger: 'blur' }
          ]"
          ><el-input
            v-model="newPassword"
            type="password"
            required
            minlength="12"
            maxlength="256"
            autocomplete="new-password"
        /></el-form-item>
        <p class="muted">12–128 个 Unicode 字符，UTF-8 最多 512 字节。重置后已有会话立即失效。</p>
        <OperationFeedback :failure="failure" />
        <div class="form-actions">
          <el-button native-type="button" :disabled="pending" @click="closePasswordReset"
            >取消</el-button
          ><el-button type="primary" class="primary" native-type="submit" :disabled="pending"
            >确认重置</el-button
          >
        </div>
      </ValidatedForm></DialogPanel
    >
  </section>
</template>
