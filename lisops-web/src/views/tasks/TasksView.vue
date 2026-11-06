<script setup lang="ts">
// 任务入口只提交目录内命令，Windows探针在页面提示且服务端仍独立拒绝。
import { computed, ref, shallowRef, watch } from 'vue';
import { useRoute } from 'vue-router';
import { Document, Monitor, Plus, Refresh, Select } from '@element-plus/icons-vue';
import { createTask, listTaskCommands, listTasks } from '../../api/tasks';
import { useSession } from '../../composables/session';
import { useOperation } from '../../composables/operation';
import { useLiveRefresh } from '../../composables/live-refresh';
import { createResponseGeneration } from '../../composables/response-generation';
import type { Agent, TaskCommandCatalog, TaskPage } from '../../generated/identity-hosts-api';
import AgentSelector from '../../components/AgentSelector.vue';
import OperationFeedback from '../../components/OperationFeedback.vue';
import PageControls from '../../components/PageControls.vue';
import ValidatedForm from '../../components/ValidatedForm.vue';
import DialogPanel from '../../components/DialogPanel.vue';
import TaskDetail from './TaskDetail.vue';

const route = useRoute();
const { can } = useSession();
const agent = shallowRef<Agent | null>(null);
const commands = shallowRef<TaskCommandCatalog>([]);
const tasks = shallowRef<TaskPage>({ items: [], total: 0, page: 1, size: 20 });
const form = ref({ commandId: 'id', timeoutSeconds: 30 });
const page = ref(1);
const detail = ref<string | null>(typeof route.query.taskId === 'string' ? route.query.taskId : null);
const creating = ref(false);
const idempotencyKey = ref(crypto.randomUUID());
const action = useOperation();
const updates = useLiveRefresh(load);
const responses = createResponseGeneration();
const executable = computed(() => agent.value?.platform.startsWith('linux') ?? false);
const statusLabels = {
  CREATED: '待审批', QUEUED: '排队中', DISPATCHED: '派发中', RUNNING: '执行中',
  SUCCEEDED: '执行成功', FAILED: '执行失败', TIMED_OUT: '已超时', CANCELLED: '已取消'
};
watch([form, agent], () => { idempotencyKey.value = crypto.randomUUID(); }, { deep: true });

/** 主机切换使旧请求和旧创建意图失效，防止迟到响应关联到新主机。 */
function selectAgent(next: Agent | null): void {
  responses.invalidate(); agent.value = next; page.value = 1;
  tasks.value = { items: [], total: 0, page: 1, size: 20 }; updates.refresh();
}
/** 保留原资源代次，轮询仅更新当前主机列表。 */
async function load(): Promise<void> {
  const host = agent.value; const expected = responses.current();
  if (!host) return;
  const [catalog, next] = await Promise.all([listTaskCommands(), listTasks({ hostId: host.hostId, page: page.value, size: 20 })]);
  if (!responses.isCurrent(expected)) return;
  commands.value = catalog; tasks.value = next;
}
/** 同一未确定响应保留幂等键，成功后才为下一次显式意图更换。 */
function submit(): void {
  void action.execute(async () => {
    const host = agent.value; const command = commands.value.find((entry) => entry.id === form.value.commandId);
    if (!host || !command || !executable.value) return;
    const created = await createTask({ hostId: host.hostId, commandId: command.id,
      parameters: { args: command.arguments }, timeoutSeconds: form.value.timeoutSeconds, idempotencyKey: idempotencyKey.value });
    idempotencyKey.value = crypto.randomUUID(); creating.value = false; detail.value = created.id; updates.refresh();
  });
}
/** 翻页使上次读取失效，避免旧页覆盖当前筛选。 */
function turnPage(next: number): void { responses.invalidate(); page.value = next; updates.refresh(); }
</script>

<template>
  <section class="task-page">
    <header class="page-heading">
      <div><h1>受控任务</h1><p class="muted">查看主机任务、审批记录与执行结果。</p></div>
      <div class="button-row">
        <el-button :icon="Refresh" :loading="updates.pending.value" @click="updates.refresh">刷新</el-button>
        <el-button v-if="can('task:create')" type="primary" :icon="Plus" :disabled="!agent || !executable || action.pending.value" @click="creating = true">申请任务</el-button>
      </div>
    </header>
    <AgentSelector class="compact-selector" :disabled="action.pending.value || creating" @select="selectAgent" />
    <OperationFeedback :failure="updates.failure.value" /><OperationFeedback :failure="action.failure.value" />
    <p v-if="agent && updates.stale.value" class="stale-notice">任务列表正在刷新或已陈旧，请以刷新后的记录为准。</p>
    <template v-if="agent">
      <p v-if="!executable" class="stale-notice">Windows探针仅支持采集和心跳，任务执行不可用。</p>
      <DialogPanel v-if="creating && can('task:create')" title="申请只读任务" :busy="action.pending.value" @close="creating = false">
          <p class="muted">目标主机：{{ agent.name }}。提交申请后，由其他授权人员审批。</p>
          <ValidatedForm :model="form" class="form-stack" @submit.prevent="submit">
            <el-form-item label="受控命令" prop="commandId" :rules="[{ required: true, message: '请选择目录命令' }]">
              <el-select v-model="form.commandId" :disabled="action.pending.value || !executable"><el-option v-for="command in commands" :key="command.id" :value="command.id" :label="`${command.id} ${command.arguments.join(' ')} · 目录v${command.version}`" /></el-select>
            </el-form-item>
            <el-form-item label="执行超时（秒）" prop="timeoutSeconds"><el-input-number v-model="form.timeoutSeconds" :min="1" :max="300" :disabled="action.pending.value" /></el-form-item>
            <el-button type="primary" :icon="Select" native-type="submit" :loading="action.pending.value" :disabled="!executable || !commands.length">提交审批</el-button>
          </ValidatedForm>
          <OperationFeedback :failure="action.failure.value" />
          <p class="fine-print">仅支持目录内命令；提交申请不会立即执行。</p>
      </DialogPanel>
      <div class="card">
        <div class="panel-heading"><div class="task-list-title"><h2>任务记录</h2><span class="muted">共 {{ tasks.total }} 条</span></div><span v-if="updates.updatedAt.value" class="muted task-update">更新于 {{ updates.updatedAt.value.toLocaleTimeString() }}</span></div>
        <div class="table-scroll"><el-table :data="tasks.items" :aria-busy="updates.pending.value">
        <!-- @vue-generic {TaskPage['items'][number]} -->
        <el-table-column label="任务 / 命令" min-width="220"><template #default="{ row }"><el-button link type="primary" class="mono" @click="detail = row.id">{{ row.id }}</el-button><small>{{ row.commandId }} · 第 {{ row.attempt }} 次申请</small></template></el-table-column>
        <!-- @vue-generic {TaskPage['items'][number]} -->
        <el-table-column label="状态" min-width="160"><template #default="{ row }"><span class="status-pill" :class="`task-status-${row.status.toLowerCase()}`">{{ statusLabels[row.status] }}</span><small v-if="row.status === 'CREATED'">尚未批准，不会入队</small><small v-if="row.cancelRequested">已请求取消，等待确认</small></template></el-table-column>
        <!-- @vue-generic {TaskPage['items'][number]} -->
        <el-table-column label="结果确认" min-width="210"><template #default="{ row }"><strong v-if="row.requiresManualReview" class="review-required">结果未知，需人工复核</strong><span v-else class="muted">以最终结果与终止证明为准</span></template></el-table-column>
        <!-- @vue-generic {TaskPage['items'][number]} -->
        <el-table-column label="创建时间" min-width="180"><template #default="{ row }">{{ new Date(row.createdAt).toLocaleString() }}</template></el-table-column>
        <template #empty><div class="task-empty"><el-icon><Document /></el-icon><p>{{ updates.pending.value ? '正在读取任务记录…' : '该主机暂无任务记录' }}</p><small>新申请和审批结果将在这里显示。</small></div></template>
      </el-table></div><PageControls :page="tasks.page" :size="tasks.size" :total="tasks.total" :pending="updates.pending.value" @page="turnPage" /></div>
    </template>
    <div v-else class="card task-empty"><el-icon><Monitor /></el-icon><h2>先选择一台目标主机</h2><p>选择授权范围内的探针后，即可查看任务记录并申请只读命令。</p></div>
    <TaskDetail v-if="detail" :key="detail" :task-id="detail" @open="detail = $event; updates.refresh()" @close="detail = null; updates.refresh()" />
  </section>
</template>

<style scoped>
.task-list-title { display: flex; align-items: center; gap: 12px; }
.task-list-title > span { font-size: 12px; }
.task-update { font-size: 12px; }
.task-empty { text-align: center; padding: 44px 20px; color: var(--muted); }
.task-empty > .el-icon { font-size: 30px; color: #8ca9e8; margin-bottom: 14px; }
.task-empty h2 { font-size: 16px; margin-bottom: 8px; }
.task-empty p { margin-bottom: 6px; }
.task-status-created, .task-status-queued { color: #916612; background: #fff7e6; border-color: #f5e8c7; }
.task-status-running, .task-status-dispatched { color: #285ac7; background: #eef4ff; border-color: #dce8ff; }
.task-status-succeeded { color: #1c7053; background: #edf9f3; border-color: #d8eee2; }
.task-status-failed, .task-status-timed_out { color: #a83c3c; background: #fff1f0; border-color: #f6dcda; }
.task-status-cancelled { color: #596980; background: #f1f4f8; border-color: #e2e7ef; }
.review-required { color: #a06b17; font-weight: 500; }
@media (max-width: 520px) { .task-update { display: none; } }
</style>
