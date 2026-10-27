<script setup lang="ts">
// 用户编辑入口：创建账号或更新启用状态与角色分配，提交后清除表单密码。
import { reactive } from 'vue';
import { request } from '../api/client';
import { useOperation } from '../composables/operation';
import type { Role, User } from '../generated/identity-hosts-api';
import DialogPanel from './DialogPanel.vue';
import OperationFeedback from './OperationFeedback.vue';

const props = defineProps<{ user: User | null; roles: Role[] }>();
const emit = defineEmits<{ close: []; saved: [] }>();
const { pending, failure, execute } = useOperation();
const form = reactive({
  username: props.user?.username ?? '',
  password: '',
  enabled: props.user?.enabled ?? true,
  roleIds: [...(props.user?.roleIds ?? [])]
});

/** 创建用户或更新其启用状态及角色，成功提交后清除表单密码。 */
function saveUser(): void {
  void execute(async () => {
    if (props.user)
      await request(`/users/${props.user.id}`, 'User', {
        method: 'PATCH',
        body: { enabled: form.enabled, roleIds: form.roleIds }
      });
    else
      await request('/users', 'User', {
        method: 'POST',
        body: { username: form.username, password: form.password, roleIds: form.roleIds }
      });
    form.password = '';
    emit('saved');
  });
}
</script>

<template>
  <DialogPanel :title="user ? '编辑用户' : '新建用户'" :busy="pending" @close="emit('close')">
    <form class="form-stack" @submit.prevent="saveUser">
      <label
        >用户名<input
          v-model="form.username"
          required
          minlength="3"
          maxlength="64"
          pattern="[a-z0-9][a-z0-9_.-]{2,63}"
          autocomplete="off"
          :disabled="!!user"
      /></label>
      <label v-if="!user"
        >初始密码<input
          v-model="form.password"
          type="password"
          required
          minlength="12"
          maxlength="256"
          autocomplete="new-password"
        /><small class="muted">12–128 个 Unicode 字符，UTF-8 编码最多 512 字节。</small></label
      >
      <label v-else class="checkbox-label"
        ><input v-model="form.enabled" type="checkbox" /> 启用此账户</label
      >
      <fieldset>
        <legend>分配角色</legend>
        <div class="checkbox-grid">
          <label v-for="role in roles" :key="role.id" class="checkbox-label"
            ><input v-model="form.roleIds" type="checkbox" :value="role.id" />{{ role.name }}</label
          >
        </div>
        <p v-if="!roles.length" class="muted">暂无可分配角色。</p>
      </fieldset>
      <p class="fine-print">
        角色决定动作权限，具体主机仍须单独授权。最后一个有效管理员不能被禁用或移除。
      </p>
      <OperationFeedback :failure="failure" />
      <div class="form-actions">
        <button type="button" :disabled="pending" @click="emit('close')">取消</button
        ><button class="primary" type="submit" :disabled="pending">保存用户</button>
      </div>
    </form>
  </DialogPanel>
</template>
