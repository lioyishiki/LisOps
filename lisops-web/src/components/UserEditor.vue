<script setup lang="ts">
// 用户编辑入口：创建账号或更新启用状态与角色分配，提交后清除表单密码。
import ValidatedForm from './ValidatedForm.vue';
import { reactive } from 'vue';
import { createUser, updateUser } from '../api/identity';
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
      await updateUser(props.user.id, { enabled: form.enabled, roleIds: form.roleIds });
    else
      await createUser({ username: form.username, password: form.password, roleIds: form.roleIds });
    form.password = '';
    emit('saved');
  });
}
</script>

<template>
  <DialogPanel :title="user ? '编辑用户' : '新建用户'" :busy="pending" @close="emit('close')">
    <ValidatedForm :model="form" class="form-stack" @submit.prevent="saveUser">
      <el-form-item
        label="用户名"
        prop="username"
        :rules="[
          { required: true, message: '请填写用户名', trigger: 'change' },
          { min: 3, message: '用户名至少3个字符', trigger: 'blur' },
          { max: 64, message: '用户名最多64个字符', trigger: 'blur' },
          {
            pattern: '^(?:[a-z0-9][a-z0-9_.-]{2,63})$',
            message: '用户名格式不符合要求',
            trigger: 'blur'
          }
        ]"
        ><el-input
          v-model="form.username"
          required
          minlength="3"
          maxlength="64"
          pattern="[a-z0-9][a-z0-9_.-]{2,63}"
          autocomplete="off"
          :disabled="!!user"
      /></el-form-item>
      <el-form-item
        v-if="!user"
        label="初始密码"
        prop="password"
        :rules="[
          { required: true, message: '请填写初始密码', trigger: 'change' },
          { min: 12, message: '初始密码至少12个字符', trigger: 'blur' },
          { max: 256, message: '初始密码最多256个字符', trigger: 'blur' }
        ]"
        ><el-input
          v-model="form.password"
          type="password"
          required
          minlength="12"
          maxlength="256"
          autocomplete="new-password"
        /><small class="muted"
          >12–128 个 Unicode 字符，UTF-8 编码最多 512 字节。</small
        ></el-form-item
      >
      <el-checkbox v-else v-model="form.enabled">启用此账户</el-checkbox>
      <fieldset>
        <legend>分配角色</legend>
        <el-checkbox-group v-model="form.roleIds" class="checkbox-grid">
          <el-checkbox v-for="role in roles" :key="role.id" :value="role.id">{{
            role.name
          }}</el-checkbox>
        </el-checkbox-group>
        <p v-if="!roles.length" class="muted">暂无可分配角色。</p>
      </fieldset>
      <p class="fine-print">
        角色决定动作权限，具体主机仍须单独授权。最后一个有效管理员不能被禁用或移除。
      </p>
      <OperationFeedback :failure="failure" />
      <div class="form-actions">
        <el-button native-type="button" :disabled="pending" @click="emit('close')">取消</el-button
        ><el-button type="primary" class="primary" native-type="submit" :disabled="pending"
          >保存用户</el-button
        >
      </div>
    </ValidatedForm>
  </DialogPanel>
</template>
