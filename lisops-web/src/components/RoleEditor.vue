<script setup lang="ts">
// 角色编辑入口：维护角色名称和明确选定的动作权限集合。
import { reactive } from 'vue';
import { request } from '../api/client';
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
    if (props.role)
      await request(`/roles/${props.role.id}`, 'Role', {
        method: 'PUT',
        body: { name: form.name, actions: form.actions }
      });
    else await request('/roles', 'Role', { method: 'POST', body: form });
    emit('saved');
  });
}
</script>

<template>
  <DialogPanel :title="role ? '编辑角色' : '新建角色'" :busy="pending" @close="emit('close')">
    <form class="form-stack" @submit.prevent="saveRole">
      <div class="form-grid">
        <label
          >角色编码<input
            v-model="form.code"
            required
            minlength="3"
            maxlength="64"
            pattern="[A-Z][A-Z0-9_]{2,63}"
            :disabled="!!role" /></label
        ><label>角色名称<input v-model="form.name" required maxlength="128" /></label>
      </div>
      <fieldset>
        <legend>功能动作权限</legend>
        <div class="checkbox-grid">
          <label v-for="permission in permissions" :key="permission" class="checkbox-label"
            ><input v-model="form.actions" type="checkbox" :value="permission" />
            <span class="mono">{{ permission }}</span></label
          >
        </div>
      </fieldset>
      <p class="fine-print">未勾选的动作默认拒绝。管理员角色也需要显式主机资源授权。</p>
      <OperationFeedback :failure="failure" />
      <div class="form-actions">
        <button type="button" :disabled="pending" @click="emit('close')">取消</button
        ><button class="primary" type="submit" :disabled="pending">保存角色</button>
      </div>
    </form>
  </DialogPanel>
</template>
