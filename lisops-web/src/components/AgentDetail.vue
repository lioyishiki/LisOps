<script setup lang="ts">
// 探针详情入口：展示平台确认的状态，提供改名、只读探测、身份轮换与吊销操作。
import ValidatedForm from './ValidatedForm.vue';
import { onBeforeUnmount, onMounted, ref, shallowRef } from 'vue';
import { agentStatusLabels, disconnectLabel, receiveTime } from '../api/agent-display';
import {
  getAgent,
  probeAgent,
  renameAgent,
  revokeAgentIdentity,
  rotateAgentIdentity
} from '../api/agents';
import { useLiveRefresh } from '../composables/live-refresh';
import { useOperation } from '../composables/operation';
import { createResponseGeneration } from '../composables/response-generation';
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
const agentReads = createResponseGeneration();
let mounted = false;

/** 读取探针详情，只接纳当前读取序号的响应，避免旧轮询覆盖新操作结果。 */
async function loadAgent(): Promise<void> {
  agentReads.invalidate();
  const sequence = agentReads.current();
  const loadedAgent = await getAgent(props.agentId);
  // 轮询、改名与吊销可能交错完成；旧读取不得覆盖较新的服务端状态。
  if (!agentReads.isCurrent(sequence)) return;
  agent.value = loadedAgent;
  if (!name.value) name.value = loadedAgent.name;
}

/** 接收服务端返回的变更状态，并使此前未完成的详情读取失效。 */
function applyAgentChange(changedAgent: Agent): void {
  agentReads.invalidate();
  agent.value = changedAgent;
}

/** 立即清除一次性凭证原文，并递增展示代次以拒绝迟到的签发响应。 */
function forgetSecret(): void {
  secretGeneration += 1;
  issued.value = null;
}

/** 页面隐藏时撤去凭证原文，恢复可见后也不重新展示已清除的秘密。 */
function forgetOnHidden(): void {
  if (document.hidden) forgetSecret();
}

onMounted(() => {
  mounted = true;
  document.addEventListener('visibilitychange', forgetOnHidden);
  window.addEventListener('pagehide', forgetSecret);
});
// 卸载时同时作废待完成读取与秘密展示，并解除监听，避免跨页面残留。
onBeforeUnmount(() => {
  mounted = false;
  agentReads.invalidate();
  forgetSecret();
  document.removeEventListener('visibilitychange', forgetOnHidden);
  window.removeEventListener('pagehide', forgetSecret);
});

/** 提交探针新名称，并以服务端返回的记录更新详情。 */
function rename(): void {
  void execute(async () => {
    const renamedAgent = await renameAgent(props.agentId, { name: name.value });
    applyAgentChange(renamedAgent);
    success.value = '探针名称已保存。';
  });
}

/** 轮换探针身份，在当前可见展示代次内接收一次性原文并刷新连接状态。 */
function rotateIdentity(): void {
  void execute(async () => {
    const issuanceGeneration = secretGeneration;
    confirmation.value = null;
    forgetProbe();
    const identity = await rotateAgentIdentity(props.agentId);
    agentReads.invalidate();
    // 异步签发完成时重验展示代次，隐藏或卸载后不得重新出现秘密原文。
    if (mounted && !document.hidden && issuanceGeneration === secretGeneration)
      issued.value = identity;
    await loadAgent();
    success.value = '身份已轮换，旧身份已失效。请将新身份安全地更新到探针。';
  });
}

/** 清除上一次探测结果，避免身份或连接变化后继续展示旧结论。 */
function forgetProbe(): void {
  probe.value = null;
}

/** 吊销目标探针身份，同时撤去已有凭证与探测结果并展示服务端新状态。 */
function revokeIdentity(): void {
  void execute(async () => {
    confirmation.value = null;
    forgetSecret();
    forgetProbe();
    const revokedAgent = await revokeAgentIdentity(props.agentId);
    applyAgentChange(revokedAgent);
    success.value = '探针身份已吊销。';
  });
}

/** 发起无副作用连通探测，使用当前响应替换先前结果。 */
function requestProbe(): void {
  void execute(async () => {
    forgetProbe();
    probe.value = await probeAgent(props.agentId);
  });
}
</script>

<template>
  <DialogPanel :title="agent?.name ?? '探针详情'" :busy="pending" @close="emit('close')">
    <p v-if="updates.stale.value" class="stale-notice" role="status">
      数据已陈旧，连接状态待确认。
    </p>
    <OperationFeedback :failure="updates.failure.value" />
    <template v-if="agent">
      <dl class="detail-grid">
        <dt>探针编号</dt>
        <dd class="mono break-anywhere">{{ agent.id }}</dd>
        <dt>授权主机</dt>
        <dd class="mono break-anywhere">{{ agent.hostId }}</dd>
        <dt>平台</dt>
        <dd>{{ agent.platform }}</dd>
        <dt>状态</dt>
        <dd>{{ updates.stale.value ? '待确认' : agentStatusLabels[agent.status] }}</dd>
        <dt>最后有效心跳</dt>
        <dd>{{ receiveTime(agent.lastValidHeartbeatAt) }}</dd>
        <dt>断线原因</dt>
        <dd>{{ disconnectLabel(agent.disconnectReason) }}</dd>
        <dt>已启用能力</dt>
        <dd>{{ agent.capabilities.join(' · ') || '无' }}</dd>
      </dl>
      <p class="fine-print">指标和按需进程采集以探针当前有效能力为准；日志需要明确登记本地来源。</p>
      <ValidatedForm
        :model="{ name }"
        v-if="can('host:write')"
        class="filter-row"
        @submit.prevent="rename"
      >
        <el-form-item
          label="探针名称"
          prop="name"
          :rules="[
            { required: true, message: '请填写探针名称', trigger: 'change' },
            { max: 128, message: '探针名称最多128个字符', trigger: 'blur' }
          ]"
          ><el-input v-model="name" required maxlength="128"
        /></el-form-item>
        <el-button native-type="submit" :disabled="pending">保存名称</el-button>
      </ValidatedForm>
      <div class="button-row">
        <el-button
          native-type="button"
          :disabled="pending || agent.status !== 'ONLINE' || updates.stale.value"
          @click="requestProbe"
          >连通探测</el-button
        >
        <el-button
          v-if="can('credential:issue')"
          native-type="button"
          :disabled="pending || !!issued || agent.status === 'REVOKED'"
          @click="confirmation = 'rotate'"
          >轮换身份</el-button
        >
        <el-button
          link
          type="danger"
          v-if="can('credential:revoke')"
          native-type="button"
          class="danger-link"
          :disabled="pending || agent.status === 'REVOKED'"
          @click="confirmation = 'revoke'"
          >吊销身份</el-button
        >
      </div>
      <div v-if="confirmation" class="secret-panel" role="group" aria-label="确认身份操作">
        <p>
          {{
            confirmation === 'rotate'
              ? '轮换后旧身份会失效，探针需要更新新身份才能重新连接。'
              : '吊销后探针将断开，当前身份无法再次连接。'
          }}
        </p>
        <div class="button-row">
          <el-button
            native-type="button"
            :disabled="pending"
            @click="confirmation === 'rotate' ? rotateIdentity() : revokeIdentity()"
            >确认{{ confirmation === 'rotate' ? '轮换' : '吊销' }}</el-button
          ><el-button native-type="button" @click="confirmation = null">取消</el-button>
        </div>
      </div>
      <OperationFeedback :failure="failure" :success="success" />
      <div v-if="issued" class="secret-panel" role="region" aria-label="一次性探针身份">
        <strong>请立即安全保存，仅展示一次</strong>
        <p>关闭、隐藏页面后无法再次查询。请勿发送到聊天或日志。</p>
        <label class="field-label"
          >探针身份<el-input
            type="textarea"
            :model-value="issued.credential"
            readonly
            :rows="3"
            autocomplete="off"
            spellcheck="false"
        /></label>
        <label class="field-label"
          >恢复代际<el-input :model-value="issued.recoveryGeneration" readonly
        /></label>
        <el-button native-type="button" @click="forgetSecret">我已保存，隐藏原文</el-button>
      </div>
      <div v-if="probe" class="secret-panel" role="status">
        <strong>连通探测成功</strong>
        <p>{{ probe.hostname }} · {{ probe.platform }} · {{ probe.agentVersion }}</p>
        <p class="fine-print">
          平台接收：{{ receiveTime(probe.receivedAt) }} · 关联编号 {{ probe.correlationId }}
        </p>
      </div>
    </template>
  </DialogPanel>
</template>
