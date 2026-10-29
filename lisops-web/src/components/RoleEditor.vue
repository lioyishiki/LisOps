<script setup lang="ts">
// 角色编辑入口：维护角色名称和明确选定的动作权限集合。
import ValidatedForm from './ValidatedForm.vue';
import { reactive } from 'vue';
import { createRole, updateRole } from '../api/identity';
import { useOperation } from '../composables/operation';
import type { Role } from '../generated/identity-hosts-api';
import DialogPanel from './DialogPanel.vue';
import OperationFeedback from './OperationFeedback.vue';

const props = defineProps<{ role: Role | null; permissions: string[] }>();
const emit = defineEmits<{ close: []; saved: [] }>();
const { pending, failure, execute } = useOperation();
const form = reactive({
  code: props.role?.code ?? '',
  name: props.role?.name ?? '',
  actions: [...(props.role?.actions ?? [])]
});

/** 创建角色或更新角色名称与动作集合，保存后通知身份页面刷新。 */
function saveRole(): void {
  void execute(async () => {
    if (props.role) await updateRole(props.role.id, { name: form.name, actions: form.actions });
    else await createRole(form);
    emit('saved');
  });
}
</script>

<template>
  <DialogPanel :title="role ? '编辑角色' : '新建角色'" :busy="pending" @close="emit('close')">
    <ValidatedForm :model="form" class="form-stack" @submit.prevent="saveRole">
      <div class="form-grid">
        <el-form-item
          label="角色编码"
          prop="code"
          :rules="[
            { required: true, message: '请填写角色编码', trigger: 'change' },
            { min: 3, message: '角色编码至少3个字符', trigger: 'blur' },
            { max: 64, message: '角色编码最多64个字符', trigger: 'blur' },
            {
              pattern: '^(?:[A-Z][A-Z0-9_]{2,63})$',
              message: '角色编码格式不符合要求',
              trigger: 'blur'
            }
          ]"
          ><el-input
            v-model="form.code"
            required
            minlength="3"
            maxlength="64"
            pattern="[A-Z][A-Z0-9_]{2,63}"
            :disabled="!!role" /></el-form-item
        ><el-form-item
          label="角色名称"
          prop="name"
          :rules="[
            { required: true, message: '请填写角色名称', trigger: 'change' },
            { max: 128, message: '角色名称最多128个字符', trigger: 'blur' }
          ]"
          ><el-input v-model="form.name" required maxlength="128"
        /></el-form-item>
      </div>
      <fieldset>
        <legend>功能动作权限</legend>
        <el-checkbox-group v-model="form.actions" class="checkbox-grid">
          <el-checkbox v-for="permission in permissions" :key="permission" :value="permission"
            ><span class="mono">{{ permission }}</span></el-checkbox
          >
        </el-checkbox-group>
      </fieldset>
      <p class="fine-print">未勾选的动作默认拒绝。管理员角色也需要显式主机资源授权。</p>
      <OperationFeedback :failure="failure" />
      <div class="form-actions">
        <el-button native-type="button" :disabled="pending" @click="emit('close')">取消</el-button
        ><el-button type="primary" class="primary" native-type="submit" :disabled="pending"
          >保存角色</el-button
        >
      </div>
    </ValidatedForm>
  </DialogPanel>
</template>
