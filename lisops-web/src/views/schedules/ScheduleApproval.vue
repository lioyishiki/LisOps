<script setup lang="ts">
// 审批只提交精确版本和有限UTC窗口，不能在批准时修改执行内容。
import { onMounted, ref, shallowRef } from 'vue';
import { approveSchedulePlan, getSchedulePlan, listScheduleApprovals, previewSchedule } from '../../api/schedules';
import { useOperation } from '../../composables/operation';
import { useSession } from '../../composables/session';
import type { ScheduleApprovals, SchedulePlan, SchedulePreview } from '../../generated/identity-hosts-api';
import DialogPanel from '../../components/DialogPanel.vue';
import OperationFeedback from '../../components/OperationFeedback.vue';
import ValidatedForm from '../../components/ValidatedForm.vue';

const props = defineProps<{ planId: string }>();
const emit = defineEmits<{ close: []; saved: [] }>();
const { session, can } = useSession();
const action = useOperation();
const plan = shallowRef<SchedulePlan | null>(null);
const approvals = shallowRef<ScheduleApprovals>([]);
const preview = shallowRef<SchedulePreview | null>(null);
const now = Date.now();
const form = ref({ windowStart: new Date(now).toISOString(), windowEnd: new Date(now + 3_600_000).toISOString(),
  expiresAt: new Date(now + 3_600_000).toISOString(), scheduledAtUtc: '' });

/** 重新读取精确快照和版本，而非信任页面早先缓存的批准对象。 */
async function load(): Promise<void> {
  const [current, history] = await Promise.all([getSchedulePlan(props.planId), listScheduleApprovals(props.planId)]);
  plan.value = current; approvals.value = history;
  preview.value = await previewSchedule({ cron: current.configuration.cron, zoneId: current.configuration.zoneId, tzdbVersion: current.configuration.tzdbVersion });
  form.value.scheduledAtUtc = preview.value.occurrences[0]?.scheduledAtUtc ?? '';
}
/** 服务端再次验证UTC边界、自批、资源权限、恢复代际及审批精确摘要。 */
function approve(): void {
  void action.execute(async () => {
    const current = plan.value;
    if (!current) return;
    await approveSchedulePlan(current.id, { version: current.version, planHash: current.planHash,
      windowStart: form.value.windowStart, windowEnd: form.value.windowEnd, expiresAt: form.value.expiresAt,
      scheduledAtUtc: current.configuration.approvalPolicy === 'EACH_RUN' ? form.value.scheduledAtUtc : null });
    emit('saved');
  });
}
onMounted(() => action.execute(load));
</script>

<template>
  <DialogPanel title="巡检计划审批" :busy="action.pending.value" @close="emit('close')">
    <OperationFeedback :failure="action.failure.value" />
    <template v-if="plan">
      <h2>{{ plan.configuration.name }} · v{{ plan.version }}</h2><p>创建人 {{ plan.ownerId }} · {{ plan.configuration.commandId }} · {{ JSON.stringify(plan.configuration.parameters) }}</p>
      <p>主机 {{ plan.configuration.hostIds.join('、') }}<br />{{ plan.configuration.cron }} · {{ plan.configuration.zoneId }} · tzdb {{ plan.configuration.tzdbVersion }}</p><p class="fine-print">精确摘要 {{ plan.planHash }}</p>
      <p v-if="session?.userId === plan.ownerId" class="stale-notice">创建人不能自行审批，请由具有主机授权的独立审批人处理。</p>
      <ValidatedForm v-if="can('task:approve') && session?.userId !== plan.ownerId" :model="form" @submit.prevent="approve">
        <el-form-item label="许可起点UTC（包含，ISO 8601）" prop="windowStart" :rules="[{ required: true, message: '请输入UTC起点' }]"><el-input v-model="form.windowStart" /></el-form-item>
        <el-form-item label="许可终点UTC（不包含，最长24小时）" prop="windowEnd" :rules="[{ required: true, message: '请输入UTC终点' }]"><el-input v-model="form.windowEnd" /></el-form-item>
        <el-form-item label="审批过期UTC（不晚于许可终点）" prop="expiresAt" :rules="[{ required: true, message: '请输入过期时刻' }]"><el-input v-model="form.expiresAt" /></el-form-item>
        <el-form-item v-if="plan.configuration.approvalPolicy === 'EACH_RUN'" label="本次批准的精确UTC" prop="scheduledAtUtc"><el-select v-model="form.scheduledAtUtc"><el-option v-for="occurrence in preview?.occurrences ?? []" :key="occurrence.scheduledAtUtc" :value="occurrence.scheduledAtUtc" :label="`${occurrence.scheduledAtUtc}（${occurrence.localTime}）`" /></el-select></el-form-item>
        <p class="fine-print">计划修改、停用或删除会撤销旧批准；每次触发仍重新验证创建人和审批人的当前权限。</p>
        <el-button native-type="submit" type="primary" :disabled="action.pending.value">批准这个固定版本</el-button>
      </ValidatedForm>
      <h3>最近审批</h3><ul><li v-for="approval in approvals" :key="approval.id">v{{ approval.planVersion }} · {{ approval.policy }} · {{ approval.windowStart }} 至 {{ approval.windowEnd }} · {{ approval.revokedAt ? '已撤销' : approval.consumedAt ? '已消耗' : '受有效期与当前权限约束' }}</li></ul><p v-if="!approvals.length" class="muted">尚无审批。</p>
    </template>
  </DialogPanel>
</template>
