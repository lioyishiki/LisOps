<script setup lang="ts">
// 任务详情区分持久投递、实际执行、终止证明与人工复核，不在浏览器推进状态机。
import { computed, ref, shallowRef, watch } from 'vue';
import { approveTask, cancelTask, getTask, getTaskEvents, getTaskOutput, rejectTask, retryTask, retryTaskDelivery, reviewTask } from '../../api/tasks';
import { useLiveRefresh } from '../../composables/live-refresh';
import { useOperation } from '../../composables/operation';
import { useSession } from '../../composables/session';
import type { TaskEvents, TaskOutputChunks, TaskRecord } from '../../generated/identity-hosts-api';
import DialogPanel from '../../components/DialogPanel.vue';
import OperationFeedback from '../../components/OperationFeedback.vue';

const props = defineProps<{ taskId: string }>();
const emit = defineEmits<{ close: []; open: [id: string] }>();
const { can, session } = useSession();
const task = shallowRef<TaskRecord | null>(null);
const events = shallowRef<TaskEvents>([]);
const output = shallowRef<TaskOutputChunks>([]);
const reason = ref('');
const retryKey = ref(crypto.randomUUID());
const conclusion = ref('');
const moreOutput = ref(false);
const action = useOperation();
const updates = useLiveRefresh(load);
const terminal = computed(() => !!task.value && ['SUCCEEDED', 'FAILED', 'TIMED_OUT', 'CANCELLED'].includes(task.value.status));
const independentApprover = computed(() => task.value?.ownerId !== session.value?.userId && can('task:approve'));
const deliveryCandidate = computed(() => !!task.value && !terminal.value && task.value.status !== 'CREATED'
  && (!task.value.requiresManualReview || task.value.cancelRequested) && can('task:approve'));
const retryCandidate = computed(() => !!task.value && terminal.value && task.value.executionReleased
  && !task.value.requiresManualReview && task.value.attempt < 100 && can('task:create'));
watch(reason, () => { retryKey.value = crypto.randomUUID(); });

/** 刷新时从服务端重建有界当前输出，不把旧attempt输出当成新执行结果。 */
async function load(): Promise<void> {
  const [current, timeline, chunks] = await Promise.all([getTask(props.taskId), getTaskEvents(props.taskId), getTaskOutput(props.taskId)]);
  task.value = current; events.value = timeline; output.value = chunks; moreOutput.value = chunks.length === 100;
}
/** 显式动作带上当前版本；冲突留给统一错误反馈而不覆盖其他操作者结果。 */
function decide(decision: 'approve' | 'reject' | 'cancel' | 'delivery'): void {
  void action.execute(async () => {
    const current = task.value;
    if (!current || !reason.value.trim()) return;
    const decisions = { approve: approveTask, reject: rejectTask, cancel: cancelTask, delivery: retryTaskDelivery };
    task.value = await decisions[decision](current.id, { version: current.version, reason: reason.value.trim() });
    reason.value = ''; updates.refresh();
  });
}
/** 新申请保留未确定响应的幂等键，成功后打开新任务，原详情不被新状态覆盖。 */
function reapply(): void {
  void action.execute(async () => {
    const current = task.value;
    if (!current || !reason.value.trim() || !retryCandidate.value) return;
    const created = await retryTask(current.id, { version: current.version, idempotencyKey: retryKey.value, reason: reason.value.trim() });
    emit('open', created.id);
  });
}
/** 人工结论只追加复核事实，不能替代可信终止证明或自动重试。 */
function review(): void {
  void action.execute(async () => {
    const current = task.value;
    if (!current || !conclusion.value.trim()) return;
    task.value = await reviewTask(current.id, { version: current.version, conclusion: conclusion.value.trim() });
    conclusion.value = ''; updates.refresh();
  });
}
/** 按服务端排他游标取下一页，并以attempt和sequence防止重复块插入。 */
function readMore(): void {
  void action.execute(async () => {
    const cursor = output.value.reduce((maximum, chunk) => Math.max(maximum, chunk.sequence), -1);
    const chunks = await getTaskOutput(props.taskId, cursor);
    const seen = new Set(output.value.map((chunk) => `${chunk.attempt}:${chunk.sequence}`));
    output.value = [...output.value, ...chunks.filter((chunk) => !seen.has(`${chunk.attempt}:${chunk.sequence}`))];
    moreOutput.value = chunks.length === 100;
  });
}
</script>

<template>
  <DialogPanel title="受控任务详情" :busy="action.pending.value" @close="emit('close')">
    <OperationFeedback :failure="updates.failure.value" /><OperationFeedback :failure="action.failure.value" />
    <el-button :disabled="updates.pending.value" @click="updates.refresh">刷新状态</el-button>
    <p v-if="updates.stale.value" class="stale-notice">当前详情正在刷新或已陈旧。</p>
    <template v-if="task">
      <h2>{{ task.commandId }} · {{ task.status }}</h2>
      <p>任务 {{ task.id }} · 主机 {{ task.hostId }} · attempt {{ task.attempt }} · 版本 {{ task.version }}</p>
      <p v-if="task.status === 'CREATED'">等待独立审批，任务尚未入队。</p>
      <p v-if="task.cancelRequested" class="stale-notice">已请求取消；只有确认未启动或进程组已终止后才会显示CANCELLED。</p>
      <p v-if="task.requiresManualReview" class="stale-notice" role="alert"><strong>执行结果未知，需要人工复核。</strong>{{ task.reviewReason }} 超时不代表操作没有发生，页面不会自动重新执行。</p>
      <p>执行占位：{{ task.executionReleased ? '已确认可以释放' : '尚未取得可信终止证明' }}；截止时间：{{ task.deadline ? new Date(task.deadline).toLocaleString() : '尚未设置' }}</p>
      <p v-if="task.sourcePlanId">定时来源：计划 {{ task.sourcePlanId }} v{{ task.sourcePlanVersion }} · 触发 {{ task.sourceRunId }} · 原始UTC {{ task.scheduledAtUtc }}</p>
      <p v-if="task.retryOfTaskId">重新申请来源：任务 {{ task.retryOfTaskId }} · 原 attempt {{ task.retryOfAttempt }}；这是需要独立审批的新任务。</p>
      <div v-if="(!terminal && can('task:cancel')) || (task.status === 'CREATED' && independentApprover) || deliveryCandidate || retryCandidate" class="card">
        <label class="field-label">操作原因<el-input v-model="reason" type="textarea" maxlength="512" :disabled="action.pending.value" /></label>
        <div class="button-row">
          <template v-if="task.status === 'CREATED' && independentApprover"><el-button :disabled="action.pending.value || !reason.trim()" @click="decide('approve')">批准当前版本</el-button><el-button type="danger" :disabled="action.pending.value || !reason.trim()" @click="decide('reject')">拒绝审批</el-button></template>
          <el-button v-if="!terminal && can('task:cancel')" :disabled="action.pending.value || !reason.trim() || task.cancelRequested" @click="decide('cancel')">请求取消</el-button>
          <el-button v-if="deliveryCandidate" :disabled="action.pending.value || !reason.trim()" @click="decide('delivery')">恢复未发布消息</el-button>
          <el-button v-if="retryCandidate" :disabled="action.pending.value || !reason.trim()" @click="reapply">重新申请</el-button>
        </div>
        <p v-if="deliveryCandidate" class="fine-print">仅在未发布消息的投递已停止且问题已处理后使用；保留原任务和消息，不代表已经执行。没有待恢复的未发布消息时服务端会拒绝。</p>
        <p v-if="retryCandidate" class="fine-print">仅目录允许安全重试时才能重新申请；新申请仍须独立审批，原任务与结果保留。</p>
      </div>
      <div v-if="task.requiresManualReview && can('task:review')" class="card"><label class="field-label">人工复核结论<el-input v-model="conclusion" type="textarea" maxlength="1024" /></label><p class="fine-print">仅记录结论，不清除原始未知事实，不触发新任务或重试。</p><el-button :disabled="action.pending.value || !conclusion.trim()" @click="review">保存复核结论</el-button></div>
      <h3>事实时间线</h3><ol><li v-for="event in events" :key="event.id">{{ new Date(event.occurredAt).toLocaleString() }} · {{ event.type }} · {{ event.reason }}</li></ol><p v-if="!events.length" class="muted">暂无事件。</p>
      <h3>脱敏输出</h3><p class="fine-print">stdout与stderr共享1 MiB持久化上限；已保存 {{ task.outputBytes }} 字节，额外内容会截断。</p>
      <p v-if="task.truncated || output.some((chunk) => chunk.truncated)" class="stale-notice">输出已截断，当前正文不是完整输出。</p>
      <div v-for="chunk in output" :key="`${chunk.attempt}:${chunk.sequence}`" class="card"><small>attempt {{ chunk.attempt }} · {{ chunk.stream }} #{{ chunk.sequence }}</small><pre class="task-output">{{ chunk.text }}</pre></div>
      <p v-if="!output.length" class="muted">尚无输出；这不表示任务已经成功。</p><el-button v-if="moreOutput" :disabled="action.pending.value" @click="readMore">读取更多输出</el-button>
    </template>
  </DialogPanel>
</template>

<style scoped>
.task-output { white-space: pre-wrap; overflow-wrap: anywhere; max-height: 24rem; overflow: auto; }
</style>
