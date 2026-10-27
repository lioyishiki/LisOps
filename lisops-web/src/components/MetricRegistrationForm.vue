<script setup lang="ts">
// 显式映射登记入口：只登记用户指定的挂载或网卡，不自动发现整台主机的目录和接口。
import { reactive } from 'vue';
import { request } from '../api/client';
import { useOperation } from '../composables/operation';
import type { Agent } from '../generated/identity-hosts-api';
import OperationFeedback from './OperationFeedback.vue';

const props = defineProps<{ agent: Agent }>();
const emit = defineEmits<{ registered: [] }>();
const form = reactive({ dimension: 'mount' as 'mount' | 'device', alias: '', canonicalTarget: '', deviceIdentity: '', filesystemBytes: '' });
const { pending, failure, success, execute } = useOperation();

/** 登记不可变映射，重放相同配置幂等，路径或设备变化由服务端拒绝。 */
function register(): void {
  void execute(async () => {
    await request(`/hosts/${props.agent.hostId}/metrics/registrations`, 'MetricRegistration', { method: 'POST', body: {
      agentId: props.agent.id, ...form, filesystemBytes: form.filesystemBytes ? Number(form.filesystemBytes) : null
    } });
    success.value = '采集维度已登记，请确保探针本地配置中的别名、路径及设备身份一致。';
    emit('registered');
  });
}
</script>

<template>
  <details class="card">
    <summary>登记采集维度</summary>
    <p class="muted">映射不可覆盖。磁盘填写真实规范路径及设备身份；网络填写批准的接口或 aggregate。平台登记与探针配置须一致。</p>
    <form class="form-grid" @submit.prevent="register">
      <label>类型<select v-model="form.dimension"><option value="mount">磁盘挂载</option><option value="device">网络接口 / 聚合</option></select></label>
      <label>稳定别名<input v-model="form.alias" required pattern="[a-z][a-z0-9_]{0,63}" maxlength="64" placeholder="root / aggregate / ops_test" /></label>
      <label>规范采集目标<input v-model="form.canonicalTarget" required maxlength="1024" /></label>
      <label>真实设备身份<input v-model="form.deviceIdentity" required maxlength="256" /></label>
      <label>测试文件系统容量（字节，可选）<input v-model="form.filesystemBytes" type="number" min="1" max="268435456" /></label>
      <div><button type="submit" :disabled="pending">登记映射</button></div>
    </form>
    <OperationFeedback :failure="failure" :success="success" />
  </details>
</template>
