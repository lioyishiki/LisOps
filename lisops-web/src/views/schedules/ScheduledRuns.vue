<script setup lang="ts">
// 触发历史明确区分计划决策与执行任务；跳过记录没有任务，不能展示为执行成功。
import { ref, shallowRef } from 'vue';
import { listScheduledRuns } from '../../api/schedules';
import { useLiveRefresh } from '../../composables/live-refresh';
import type { SchedulePlan, ScheduleRunPage } from '../../generated/identity-hosts-api';
import DialogPanel from '../../components/DialogPanel.vue';
import OperationFeedback from '../../components/OperationFeedback.vue';
import PageControls from '../../components/PageControls.vue';
import TaskDetail from '../tasks/TaskDetail.vue';

const props = defineProps<{ plan: SchedulePlan }>();
const emit = defineEmits<{ close: [] }>();
const page = ref(1);
const runs = shallowRef<ScheduleRunPage>({ items: [], total: 0, page: 1, size: 20 });
const detail = ref<string | null>(null);
const updates = useLiveRefresh(load);

/** 同一计划内按服务端分页读取，陈旧页不回填到新页。 */
async function load(): Promise<void> {
  const expected = page.value;
  const next = await listScheduledRuns(props.plan.id, { page: expected, size: 20 });
  if (expected === page.value) runs.value = next;
}
/** 页码变化后保持旧内容陈旧标记，等待新请求完成。 */
function turnPage(next: number): void { page.value = next; updates.refresh(); }
</script>

<template>
  <DialogPanel :title="`${plan.configuration.name}：触发历史`" @close="emit('close')">
    <OperationFeedback :failure="updates.failure.value" /><el-button :disabled="updates.pending.value" @click="updates.refresh">刷新</el-button>
    <p v-if="updates.stale.value" class="stale-notice">历史正在刷新或已陈旧。</p>
    <p class="fine-print">原始UTC与实际裁决时间分别记录。补触发仍使用原始UTC；结果未知请打开任务查看复核原因。</p>
    <div class="table-scroll"><el-table :data="runs.items">
      <!-- @vue-generic {ScheduleRunPage['items'][number]} -->
      <el-table-column label="版本 / 主机"><template #default="{ row }">v{{ row.planVersion }}<small>{{ row.hostId }}</small></template></el-table-column>
      <!-- @vue-generic {ScheduleRunPage['items'][number]} -->
      <el-table-column label="原始UTC / 实际UTC"><template #default="{ row }">{{ row.scheduledAtUtc }}<small>{{ row.actualAt }}</small></template></el-table-column>
      <!-- @vue-generic {ScheduleRunPage['items'][number]} -->
      <el-table-column label="触发决策"><template #default="{ row }">{{ row.outcome }}<small>{{ row.reason }}</small><small>汇总跳过 {{ row.skippedCount }} 次</small></template></el-table-column>
      <!-- @vue-generic {ScheduleRunPage['items'][number]} -->
      <el-table-column label="关联执行"><template #default="{ row }"><el-button v-if="row.taskId" link @click="detail = row.taskId">查看任务 {{ row.taskId }}</el-button><span v-else>未创建执行任务</span></template></el-table-column>
    </el-table></div>
    <PageControls :page="runs.page" :size="runs.size" :total="runs.total" :pending="updates.pending.value" @page="turnPage" />
    <TaskDetail v-if="detail" :key="detail" :task-id="detail" @open="detail = $event" @close="detail = null" />
  </DialogPanel>
</template>
