<script setup lang="ts">
// 主机编辑入口：复用同一表单创建资产或携带版本号更新已有资产。
import { reactive } from 'vue';
import { request } from '../api/client';
import { useOperation } from '../composables/operation';
import type { Host, HostGroup } from '../generated/identity-hosts-api';
import DialogPanel from './DialogPanel.vue';
import OperationFeedback from './OperationFeedback.vue';

const props = defineProps<{ host: Host | null; groups: HostGroup[] }>();
const emit = defineEmits<{ close: []; saved: [] }>();
const { pending, failure, execute } = useOperation();
const form = reactive({
  identifier: props.host?.identifier ?? '',
  name: props.host?.name ?? '',
  address: props.host?.address ?? '',
  description: props.host?.description ?? '',
  platform: props.host?.platform ?? 'LINUX',
  groupId: props.host?.groupId ?? ''
});

/** 创建主机或携带已有版本更新主机，保存成功后通知列表刷新。 */
function saveHost(): void {
  void execute(async () => {
    const payload = { ...form, groupId: form.groupId || null };
    if (props.host)
      await request(`/hosts/${props.host.id}`, 'Host', {
        method: 'PUT',
        body: { ...payload, version: props.host.version }
      });
    else await request('/hosts', 'Host', { method: 'POST', body: payload });
    emit('saved');
  });
}
</script>

<template>
  <DialogPanel :title="host ? '编辑主机' : '登记主机'" :busy="pending" @close="emit('close')">
    <p class="muted">登记只保存资产信息，不扫描网络、不连接设备。新主机为未注册状态。</p>
    <form class="form-stack" @submit.prevent="saveHost">
      <div class="form-grid">
        <label
          >唯一标识<input
            v-model="form.identifier"
            required
            maxlength="64"
            pattern="[A-Za-z0-9][A-Za-z0-9._-]{0,63}"
            autocomplete="off"
        /></label>
        <label>主机名称<input v-model="form.name" required maxlength="128" /></label>
      </div>
      <label
        >地址<input
          v-model="form.address"
          required
          maxlength="253"
          placeholder="DNS 名称、IPv4 或 IPv6"
      /></label>
      <div class="form-grid">
        <label
          >平台<select v-model="form.platform">
            <option value="LINUX">Linux</option>
            <option value="WINDOWS">Windows</option>
          </select></label
        >
        <label
          >所属分组<select v-model="form.groupId">
            <option value="">未分组</option>
            <option
              v-if="host?.groupId && !groups.some((group) => group.id === host?.groupId)"
              :value="host.groupId"
            >
              {{ host.groupId }}
            </option>
            <option v-for="group in groups" :key="group.id" :value="group.id">
              {{ group.name }}
            </option>
          </select></label
        >
      </div>
      <label>说明<textarea v-model="form.description" rows="3" maxlength="1000" /></label>
      <OperationFeedback :failure="failure" />
      <div class="form-actions">
        <button type="button" :disabled="pending" @click="emit('close')">取消</button
        ><button class="primary" type="submit" :disabled="pending">
          {{ pending ? '正在保存…' : '保存主机' }}
        </button>
      </div>
    </form>
  </DialogPanel>
</template>
