<script setup lang="ts">
import { onBeforeUnmount, onMounted, ref, shallowRef } from 'vue';
import { agentStatusLabels, disconnectLabel, receiveTime } from '../api/agent-display';
import { request } from '../api/client';
import { useLiveRefresh } from '../composables/live-refresh';
import { useOperation } from '../composables/operation';
import { useSession } from '../composables/session';
import type { Agent, AgentIdentity, AgentProbe } from '../generated/identity-hosts-api';
import DialogPanel from './DialogPanel.vue';
import OperationFeedback from './OperationFeedback.vue';

const props = defineProps<{ agentId: string }>();
const emit = defineEmits<{ close: [] }>();
const { can } = useSession();
const agent = shallowRef<Agent | null>(null);
const issued = shallowRef<AgentIdentity | null>(null);
const probe = shallowRef<AgentProbe | null>(null);
const name = ref('');
const confirmation = ref<'rotate' | 'revoke' | null>(null);
const updates = useLiveRefresh(loadAgent);
const { pending, failure, success, execute } = useOperation();
let secretGeneration = 0;
let agentReadSequence = 0;
let mounted = false;

async function loadAgent(): Promise<void> {
  const sequence = ++agentReadSequence;
  const loadedAgent = await request(`/agents/${props.agentId}`, 'Agent');
  if (sequence !== agentReadSequence) return;
  agent.value = loadedAgent;
  if (!name.value) name.value = loadedAgent.name;
}

function applyAgentChange(changedAgent: Agent): void {
  agentReadSequence += 1;
  agent.value = changedAgent;
}

function forgetSecret(): void {
  secretGeneration += 1;
  issued.value = null;
}

function forgetOnHidden(): void {
  if (document.hidden) forgetSecret();
}

onMounted(() => {
  mounted = true;
  document.addEventListener('visibilitychange', forgetOnHidden);
  window.addEventListener('pagehide', forgetSecret);
});
onBeforeUnmount(() => {
  mounted = false;
  agentReadSequence += 1;
  forgetSecret();
  document.removeEventListener('visibilitychange', forgetOnHidden);
  window.removeEventListener('pagehide', forgetSecret);
});

function rename(): void {
  void execute(async () => {
    const renamedAgent = await request(`/agents/${props.agentId}`, 'Agent', { method: 'PATCH', body: { name: name.value } });
    applyAgentChange(renamedAgent);
    success.value = '探针名称已保存。';
  });
}

function rotateIdentity(): void {
  void execute(async () => {
    const issuanceGeneration = secretGeneration;
    confirmation.value = null;
    forgetProbe();
    const identity = await request(`/agents/${props.agentId}/credentials/rotate`, 'AgentIdentity', { method: 'POST' });
    agentReadSequence += 1;
    if (mounted && !document.hidden && issuanceGeneration === secretGeneration) issued.value = identity;
    await loadAgent();
    success.value = '身份已轮换，旧身份已失效。请将新身份安全地更新到探针。';
  });
}

function forgetProbe(): void {
  probe.value = null;
}

function revokeIdentity(): void {
  void execute(async () => {
    confirmation.value = null;
    forgetSecret();
    forgetProbe();
    const revokedAgent = await request(`/agents/${props.agentId}/revoke`, 'Agent', { method: 'POST' });
    applyAgentChange(revokedAgent);
    success.value = '探针身份已吊销。';
  });
}

function requestProbe(): void {
  void execute(async () => {
    forgetProbe();
    probe.value = await request(`/agents/${props.agentId}/probe`, 'AgentProbe', { method: 'POST' });
  });
}
</script>

<template>
  <DialogPanel :title="agent?.name ?? '探针详情'" :busy="pending" @close="emit('close')">
    <p v-if="updates.stale.value" class="stale-notice" role="status">数据已陈旧，连接状态待确认。</p>
    <OperationFeedback :failure="updates.failure.value" />
    <template v-if="agent">
      <dl class="detail-grid">
        <dt>探针编号</dt><dd class="mono break-anywhere">{{ agent.id }}</dd>
        <dt>授权主机</dt><dd class="mono break-anywhere">{{ agent.hostId }}</dd>
        <dt>平台</dt><dd>{{ agent.platform }}</dd>
        <dt>状态</dt><dd>{{ updates.stale.value ? '待确认' : agentStatusLabels[agent.status] }}</dd>
        <dt>最后有效心跳</dt><dd>{{ receiveTime(agent.lastValidHeartbeatAt) }}</dd>
        <dt>断线原因</dt><dd>{{ disconnectLabel(agent.disconnectReason) }}</dd>
        <dt>已启用能力</dt><dd>{{ agent.capabilities.join(' · ') || '无' }}</dd>
      </dl>
      <p class="fine-print">当前支持基础信息与心跳采集。</p>
      <form v-if="can('host:write')" class="filter-row" @submit.prevent="rename">
        <label>探针名称<input v-model="name" required maxlength="128" /></label>
        <button type="submit" :disabled="pending">保存名称</button>
      </form>
      <div class="button-row">
        <button type="button" :disabled="pending || agent.status !== 'ONLINE' || updates.stale.value" @click="requestProbe">连通探测</button>
        <button v-if="can('credential:issue')" type="button" :disabled="pending || !!issued || agent.status === 'REVOKED'" @click="confirmation = 'rotate'">轮换身份</button>
        <button v-if="can('credential:revoke')" type="button" class="danger-link" :disabled="pending || agent.status === 'REVOKED'" @click="confirmation = 'revoke'">吊销身份</button>
      </div>
      <div v-if="confirmation" class="secret-panel" role="group" aria-label="确认身份操作">
        <p>{{ confirmation === 'rotate' ? '轮换后旧身份会失效，探针需要更新新身份才能重新连接。' : '吊销后探针将断开，当前身份无法再次连接。' }}</p>
        <div class="button-row"><button type="button" :disabled="pending" @click="confirmation === 'rotate' ? rotateIdentity() : revokeIdentity()">确认{{ confirmation === 'rotate' ? '轮换' : '吊销' }}</button><button type="button" @click="confirmation = null">取消</button></div>
      </div>
      <OperationFeedback :failure="failure" :success="success" />
      <div v-if="issued" class="secret-panel" role="region" aria-label="一次性探针身份">
        <strong>请立即安全保存，仅展示一次</strong>
        <p>关闭、隐藏页面后无法再次查询。请勿发送到聊天或日志。</p>
        <label>探针身份<textarea :value="issued.credential" readonly rows="3" autocomplete="off" spellcheck="false" /></label>
        <label>恢复代际<input :value="issued.recoveryGeneration" readonly /></label>
        <button type="button" @click="forgetSecret">我已保存，隐藏原文</button>
      </div>
      <div v-if="probe" class="secret-panel" role="status">
        <strong>连通探测成功</strong><p>{{ probe.hostname }} · {{ probe.platform }} · {{ probe.agentVersion }}</p>
        <p class="fine-print">平台接收：{{ receiveTime(probe.receivedAt) }} · 关联编号 {{ probe.correlationId }}</p>
      </div>
    </template>
  </DialogPanel>
</template>
