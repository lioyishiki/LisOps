<script setup lang="ts">
// 计划页面提供owner维护、独立审批和触发历史；API始终重新校验当前权限及精确版本。
import { shallowRef } from 'vue';
import { deleteSchedulePlan, enableSchedulePlan, listSchedulePlans } from '../../api/schedules';
import { useLiveRefresh } from '../../composables/live-refresh';
import { useOperation } from '../../composables/operation';
import { useSession } from '../../composables/session';
import type { SchedulePlan, SchedulePlans } from '../../generated/identity-hosts-api';
import OperationFeedback from '../../components/OperationFeedback.vue';
import DialogPanel from '../../components/DialogPanel.vue';
import SchedulePlanEditor from './SchedulePlanEditor.vue';
import ScheduleApproval from './ScheduleApproval.vue';
import ScheduledRuns from './ScheduledRuns.vue';

const { can, session } = useSession();
const plans = shallowRef<SchedulePlans>([]);
const editor = shallowRef<{ plan: SchedulePlan | null } | null>(null);
const approving = shallowRef<SchedulePlan | null>(null);
const history = shallowRef<SchedulePlan | null>(null);
const deleting = shallowRef<SchedulePlan | null>(null);
const action = useOperation();
const updates = useLiveRefresh(load);

/** 每次从服务端读取当前完整资源范围，页面不根据主机分组自行扩大授权。 */
async function load(): Promise<void> { plans.value = await listSchedulePlans(); }
/** 明确目标启停，停用会撤销旧批准，重新启用需要新许可。 */
function toggle(plan: SchedulePlan): void {
  void action.execute(async () => {
    await enableSchedulePlan(plan.id, { version: plan.version, enabled: !plan.enabled }); updates.refresh();
  });
}
/** 显式确认软删除，历史和正在执行的任务不被浏览器隐藏为取消。 */
function remove(): void {
  void action.execute(async () => {
    if (!deleting.value) return;
    await deleteSchedulePlan(deleting.value.id, deleting.value.version); deleting.value = null; updates.refresh();
  });
}
/** 编辑或审批完成后刷新最新版本，旧弹窗不保留可复用的批准内容。 */
function saved(): void { editor.value = null; approving.value = null; updates.refresh(); }
</script>

<template>
  <section>
    <header class="page-heading"><div><p class="eyebrow">SCHEDULED INSPECTIONS</p><h1>定时巡检</h1><p class="muted">固定只读命令、有限独立审批、明确时区和触发事实。</p></div><div class="button-row"><el-button :disabled="updates.pending.value" @click="updates.refresh">刷新</el-button><el-button v-if="can('task:create')" :disabled="action.pending.value" @click="editor = { plan: null }">新建计划</el-button></div></header>
    <OperationFeedback :failure="updates.failure.value" /><OperationFeedback :failure="action.failure.value" />
    <p v-if="updates.stale.value" class="stale-notice">计划列表正在刷新或已陈旧。</p>
    <p class="fine-print">新建和修改默认停用。停止、修改或删除会撤销旧批准；已有未知执行继续占位，同计划同主机不会重叠执行。</p>
    <div class="card table-scroll"><el-table :data="plans">
      <!-- @vue-generic {SchedulePlan} -->
      <el-table-column label="计划 / 版本"><template #default="{ row }">{{ row.configuration.name }} · v{{ row.version }}<small>{{ row.id }} · owner {{ row.ownerId }}</small></template></el-table-column>
      <!-- @vue-generic {SchedulePlan} -->
      <el-table-column label="命令 / 主机"><template #default="{ row }">{{ row.configuration.commandId }} · 目录v{{ row.catalogVersion }}<small>{{ row.configuration.hostIds.join('、') }}</small></template></el-table-column>
      <!-- @vue-generic {SchedulePlan} -->
      <el-table-column label="触发规则"><template #default="{ row }">{{ row.configuration.cron }}<small>{{ row.configuration.zoneId }} · tzdb {{ row.configuration.tzdbVersion }}</small><small>下次UTC {{ row.nextFireAt ?? '未设置' }}</small></template></el-table-column>
      <!-- @vue-generic {SchedulePlan} -->
      <el-table-column label="状态 / 策略"><template #default="{ row }">{{ row.enabled ? '启用' : '停用' }}<small>{{ row.configuration.misfirePolicy }} / overlap SKIP</small><small>{{ row.configuration.approvalPolicy }}</small><strong v-if="row.blockedReason">{{ row.blockedReason }}</strong></template></el-table-column>
      <!-- @vue-generic {SchedulePlan} -->
      <el-table-column label="操作"><template #default="{ row }"><div class="button-row"><template v-if="can('task:create') && row.ownerId === session?.userId"><el-button :disabled="action.pending.value" @click="editor = { plan: row }">编辑</el-button><el-button :disabled="action.pending.value" @click="toggle(row)">{{ row.enabled ? '停用并撤销批准' : '启用' }}</el-button><el-button link type="danger" @click="deleting = row">删除</el-button></template><el-button @click="approving = row">审批与许可</el-button><el-button @click="history = row">触发历史</el-button></div></template></el-table-column>
      <template #empty><span>当前授权范围内尚无计划。</span></template>
    </el-table></div>
    <SchedulePlanEditor v-if="editor" :key="editor.plan?.id ?? 'new'" :plan="editor.plan" @close="editor = null" @saved="saved" />
    <ScheduleApproval v-if="approving" :key="approving.id" :plan-id="approving.id" @close="approving = null" @saved="saved" />
    <ScheduledRuns v-if="history" :key="history.id" :plan="history" @close="history = null" />
    <DialogPanel v-if="deleting" title="删除巡检计划" :busy="action.pending.value" @close="deleting = null"><p>确认停止并删除“{{ deleting.configuration.name }}”？历史触发和已开始任务会保留，已开始任务需在任务页面单独请求取消。</p><el-button type="danger" :disabled="action.pending.value" @click="remove">确认删除</el-button><OperationFeedback :failure="action.failure.value" /></DialogPanel>
  </section>
</template>
