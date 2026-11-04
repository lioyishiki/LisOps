<script setup lang="ts">
// 任务入口只提交目录内命令，Windows探针在页面提示且服务端仍独立拒绝。
import { computed, ref, shallowRef, watch } from 'vue';
import { useRoute } from 'vue-router';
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
import TaskDetail from './TaskDetail.vue';

const route = useRoute();
const { can } = useSession();
const agent = shallowRef<Agent | null>(null);
const commands = shallowRef<TaskCommandCatalog>([]);
const tasks = shallowRef<TaskPage>({ items: [], total: 0, page: 1, size: 20 });
const form = ref({ commandId: 'id', timeoutSeconds: 30 });
const page = ref(1);
const detail = ref<string | null>(typeof route.query.taskId === 'string' ? route.query.taskId : null);
const idempotencyKey = ref(crypto.randomUUID());
const action = useOperation();
const updates = useLiveRefresh(load);
const responses = createResponseGeneration();
const executable = computed(() => agent.value?.platform.startsWith('linux') ?? false);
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
    idempotencyKey.value = crypto.randomUUID(); detail.value = created.id; updates.refresh();
  });
}
/** 翻页使上次读取失效，避免旧页覆盖当前筛选。 */
function turnPage(next: number): void { responses.invalidate(); page.value = next; updates.refresh(); }
</script>

<template>
  <section>
    <header class="page-heading"><div><p class="eyebrow">CONTROLLED TASKS</p><h1>受控任务</h1><p class="muted">提交与审批分离；队列收到消息、进程开始和最终结果分别记录。</p></div><el-button :disabled="updates.pending.value" @click="updates.refresh">刷新</el-button></header>
    <AgentSelector :disabled="action.pending.value" @select="selectAgent" />
    <OperationFeedback :failure="updates.failure.value" /><OperationFeedback :failure="action.failure.value" />
    <p v-if="updates.stale.value" class="stale-notice">任务列表正在刷新或已陈旧。</p>
    <template v-if="agent">
      <p v-if="!executable" class="stale-notice">Windows探针仅支持采集和心跳，任务执行不可用。</p>
      <div v-if="can('task:create')" class="card">
        <h2>申请只读命令</h2>
        <ValidatedForm :model="form" class="filter-row" @submit.prevent="submit">
          <el-form-item label="受控命令" prop="commandId" :rules="[{ required: true, message: '请选择目录命令' }]">
            <el-select v-model="form.commandId" :disabled="action.pending.value || !executable"><el-option v-for="command in commands" :key="command.id" :value="command.id" :label="`${command.id} ${command.arguments.join(' ')} · 目录v${command.version}`" /></el-select>
          </el-form-item>
          <el-form-item label="执行超时（秒）" prop="timeoutSeconds"><el-input-number v-model="form.timeoutSeconds" :min="1" :max="300" :disabled="action.pending.value" /></el-form-item>
          <el-button native-type="submit" :disabled="action.pending.value || !executable || !commands.length">提交审批</el-button>
        </ValidatedForm>
      </div>
      <div class="card table-scroll"><el-table :data="tasks.items">
        <!-- @vue-generic {TaskPage['items'][number]} -->
        <el-table-column label="任务 / 命令"><template #default="{ row }"><el-button link @click="detail = row.id">{{ row.id }}</el-button><small>{{ row.commandId }} · attempt {{ row.attempt }}</small></template></el-table-column>
        <!-- @vue-generic {TaskPage['items'][number]} -->
        <el-table-column label="状态"><template #default="{ row }">{{ row.status }}<small v-if="row.status === 'CREATED'">尚未批准，不会入队</small><small v-if="row.cancelRequested">已请求取消，等待确认</small></template></el-table-column>
        <!-- @vue-generic {TaskPage['items'][number]} -->
        <el-table-column label="结果确定性"><template #default="{ row }"><strong v-if="row.requiresManualReview">结果未知，需人工复核</strong><span v-else>以最终结果与终止证明为准</span></template></el-table-column>
        <!-- @vue-generic {TaskPage['items'][number]} -->
        <el-table-column label="创建时间"><template #default="{ row }">{{ new Date(row.createdAt).toLocaleString() }}</template></el-table-column>
      </el-table><PageControls :page="tasks.page" :size="tasks.size" :total="tasks.total" :pending="updates.pending.value" @page="turnPage" /></div>
    </template>
    <TaskDetail v-if="detail" :key="detail" :task-id="detail" @open="detail = $event; updates.refresh()" @close="detail = null; updates.refresh()" />
  </section>
</template>
