<script setup lang="ts">
// 主机范围授权入口：管理用户或角色可访问的主机，不替代角色的动作权限。
import ValidatedForm from './ValidatedForm.vue';
import { onMounted, ref } from 'vue';
import { createHostGrant, deleteHostGrant, listHostGrants } from '../api/grants';
import { listRoles, listUsers } from '../api/identity';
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
const hostId = props.host.id;

/** 查询目标主机的现有资源范围授权。 */
async function loadGrants(): Promise<void> {
  grants.value = await listHostGrants(hostId);
}

onMounted(() =>
  execute(async () => {
    await loadGrants();
    if (can('identity:manage'))
      [users.value, roles.value] = await Promise.all([listUsers(), listRoles()]);
  })
);

/** 为选定用户或角色授予主机范围，成功后重新读取授权列表。 */
function addGrant(): void {
  void execute(async () => {
    await createHostGrant(
      hostId,
      subjectType.value === 'user'
        ? { userId: subjectId.value, roleId: null }
        : { userId: null, roleId: subjectId.value }
    );
    subjectId.value = '';
    await loadGrants();
    success.value = '主机范围授权已保存。动作权限仍由角色决定。';
  });
}

/** 撤销指定主机授权，并读取服务端最新列表。 */
function removeGrant(grant: HostGrant): void {
  void execute(async () => {
    await deleteHostGrant(hostId, grant.id);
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
    <ValidatedForm
      :model="{ subjectType, subjectId }"
      class="form-stack"
      @submit.prevent="addGrant"
    >
      <div class="form-grid">
        <el-form-item label="授权对象" prop="subjectType"
          ><el-select v-model="subjectType" @change="subjectId = ''">
            <el-option value="user" :label="'用户'" />
            <el-option value="role" :label="'角色'" /> </el-select
        ></el-form-item>
        <el-form-item
          label="对象"
          prop="subjectId"
          :rules="[{ required: true, message: '请选择对象', trigger: 'change' }]"
          ><el-select v-if="can('identity:manage')" v-model="subjectId" required>
            <el-option value="" disabled :label="'选择对象'" />
            <template v-if="subjectType === 'user'"
              ><el-option
                v-for="user in users"
                :key="user.id"
                :value="user.id"
                :label="`${user.username}`"
            /></template>
            <template v-else
              ><el-option
                v-for="role in roles"
                :key="role.id"
                :value="role.id"
                :label="`${role.name}`"
            /></template> </el-select
          ><el-input
            v-else
            v-model="subjectId"
            required
            pattern="[0-9a-fA-F-]{36}"
            placeholder="对象 ID（十进制）"
        /></el-form-item>
      </div>
      <el-button type="primary" class="primary" native-type="submit" :disabled="pending"
        >添加授权</el-button
      >
    </ValidatedForm>
    <OperationFeedback :failure="failure" :success="success" />
    <div class="table-scroll">
      <el-table :data="grants">
        <!-- @vue-generic {HostGrant} -->
        <el-table-column label="类型"
          ><template #default="{ row: grant }">{{
            grant.userId ? '用户' : '角色'
          }}</template></el-table-column
        >
        <!-- @vue-generic {HostGrant} -->
        <el-table-column label="对象"
          ><template #default="{ row: grant }"
            ><span class="break-anywhere">{{ subjectLabel(grant) }}</span></template
          ></el-table-column
        >
        <!-- @vue-generic {HostGrant} -->
        <el-table-column label="操作"
          ><template #default="{ row: grant }">
            <el-button
              link
              type="danger"
              class="danger-link"
              native-type="button"
              :disabled="pending"
              @click="removeGrant(grant)"
            >
              撤销
            </el-button>
          </template></el-table-column
        >
        <template #empty
          ><span v-if="!pending &amp;&amp; !failure &amp;&amp; !grants.length"
            >暂无显式主机授权</span
          ></template
        >
      </el-table>
    </div>
  </DialogPanel>
</template>
