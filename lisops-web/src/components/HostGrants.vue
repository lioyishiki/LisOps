<script setup lang="ts">
// 主机范围授权入口：管理用户或角色可访问的主机，不替代角色的动作权限。
import { onMounted, ref } from 'vue';
import { request } from '../api/client';
import { useOperation } from '../composables/operation';
import { useSession } from '../composables/session';
import type { Host, HostGrant, Role, User } from '../generated/identity-hosts-api';
import DialogPanel from './DialogPanel.vue';
import OperationFeedback from './OperationFeedback.vue';

const props = defineProps<{ host: Host }>();
const emit = defineEmits<{ close: [] }>();
const { can } = useSession();
const { pending, failure, success, execute } = useOperation();
const grants = ref<HostGrant[]>([]);
const users = ref<User[]>([]);
const roles = ref<Role[]>([]);
const subjectType = ref<'user' | 'role'>('user');
const subjectId = ref('');
const basePath = `/hosts/${props.host.id}/grants`;

/** 查询目标主机的现有资源范围授权。 */
async function loadGrants(): Promise<void> {
  grants.value = await request(basePath, 'HostGrants');
}

onMounted(() =>
  execute(async () => {
    await loadGrants();
    if (can('identity:manage'))
      [users.value, roles.value] = await Promise.all([
        request('/users', 'Users'),
        request('/roles', 'Roles')
      ]);
  })
);

/** 为选定用户或角色授予主机范围，成功后重新读取授权列表。 */
function addGrant(): void {
  void execute(async () => {
    await request(basePath, 'HostGrant', {
      method: 'POST',
      body: {
        userId: subjectType.value === 'user' ? subjectId.value : null,
        roleId: subjectType.value === 'role' ? subjectId.value : null
      }
    });
    subjectId.value = '';
    await loadGrants();
    success.value = '主机范围授权已保存。动作权限仍由角色决定。';
  });
}

/** 撤销指定主机授权，并读取服务端最新列表。 */
function removeGrant(grant: HostGrant): void {
  void execute(async () => {
    await request(`${basePath}/${grant.id}`, 'NullResult', { method: 'DELETE' });
    await loadGrants();
    success.value = '授权已撤销。';
  });
}

/** 将授权主体 ID 显示为用户或角色名称，无可见名称时保留 ID。 */
function subjectLabel(grant: HostGrant): string {
  if (grant.userId)
    return users.value.find((user) => user.id === grant.userId)?.username ?? grant.userId;
  return roles.value.find((role) => role.id === grant.roleId)?.name ?? grant.roleId ?? '';
}
</script>

<template>
  <DialogPanel :title="`${host.name} · 主机授权`" :busy="pending" @close="emit('close')">
    <p class="muted">授权只决定可访问的主机范围。功能动作由角色权限决定，分组不产生授权。</p>
    <form class="form-stack" @submit.prevent="addGrant">
      <div class="form-grid">
        <label
          >授权对象<select v-model="subjectType" @change="subjectId = ''">
            <option value="user">用户</option>
            <option value="role">角色</option>
          </select></label
        >
        <label
          >对象
          <select v-if="can('identity:manage')" v-model="subjectId" required>
            <option value="" disabled>选择对象</option>
            <template v-if="subjectType === 'user'"
              ><option v-for="user in users" :key="user.id" :value="user.id">
                {{ user.username }}
              </option></template
            >
            <template v-else
              ><option v-for="role in roles" :key="role.id" :value="role.id">
                {{ role.name }}
              </option></template
            >
          </select>
          <input
            v-else
            v-model="subjectId"
            required
            pattern="[0-9a-fA-F-]{36}"
            placeholder="对象 UUID"
          />
        </label>
      </div>
      <button class="primary" type="submit" :disabled="pending">添加授权</button>
    </form>
    <OperationFeedback :failure="failure" :success="success" />
    <div class="table-scroll">
      <table>
        <thead>
          <tr>
            <th>类型</th>
            <th>对象</th>
            <th>操作</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="grant in grants" :key="grant.id">
            <td>{{ grant.userId ? '用户' : '角色' }}</td>
            <td class="break-anywhere">{{ subjectLabel(grant) }}</td>
            <td>
              <button
                class="danger-link"
                type="button"
                :disabled="pending"
                @click="removeGrant(grant)"
              >
                撤销
              </button>
            </td>
          </tr>
          <tr v-if="!pending && !failure && !grants.length">
            <td colspan="3" class="empty-cell">暂无显式主机授权</td>
          </tr>
        </tbody>
      </table>
    </div>
  </DialogPanel>
</template>
