<script setup lang="ts">
// 计划页面提供owner维护、独立审批和触发历史；API始终重新校验当前权限及精确版本。
import { shallowRef } from 'vue';
import { Calendar, Plus, Refresh } from '@element-plus/icons-vue';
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
  <section class="schedule-page">
    <header class="page-heading"><div><h1>定时巡检</h1><p class="muted">配置执行规则，管理独立审批与触发记录。</p></div><div class="button-row"><el-button :icon="Refresh" :loading="updates.pending.value" @click="updates.refresh">刷新</el-button><el-button v-if="can('task:create')" type="primary" :icon="Plus" :disabled="action.pending.value" @click="editor = { plan: null }">新建计划</el-button></div></header>
    <OperationFeedback :failure="updates.failure.value" /><OperationFeedback :failure="action.failure.value" />
    <p v-if="updates.stale.value" class="stale-notice">计划列表正在刷新或已陈旧。</p>
    <div class="card">
      <div class="panel-heading"><div><h2>巡检计划</h2><p class="panel-description">管理执行规则、独立审批与每次触发记录。</p></div><el-tag effect="light">只读命令</el-tag></div>
      <p class="schedule-notice">停用、修改或删除将撤销旧审批。执行结果未知时保留占位，同计划同主机不会重叠执行。</p>
      <div class="table-scroll"><el-table :data="plans" :aria-busy="updates.pending.value">
      <!-- @vue-generic {SchedulePlan} -->
      <el-table-column label="计划名称" min-width="190"><template #default="{ row }"><strong>{{ row.configuration.name }}</strong><small class="mono">{{ row.id }} · v{{ row.version }}</small><small>创建者 {{ row.ownerId }}</small></template></el-table-column>
      <!-- @vue-generic {SchedulePlan} -->
      <el-table-column label="执行目标" min-width="170"><template #default="{ row }"><span class="mono">{{ row.configuration.commandId }}</span> · 目录 v{{ row.catalogVersion }}<small class="mono">{{ row.configuration.hostIds.join('、') }}</small></template></el-table-column>
      <!-- @vue-generic {SchedulePlan} -->
      <el-table-column label="触发规则" min-width="230"><template #default="{ row }"><span class="mono">{{ row.configuration.cron }}</span><small>{{ row.configuration.zoneId }} · tzdb {{ row.configuration.tzdbVersion }}</small><small>下次 UTC {{ row.nextFireAt ?? '未设置' }}</small></template></el-table-column>
      <!-- @vue-generic {SchedulePlan} -->
      <el-table-column label="计划状态" min-width="170"><template #default="{ row }"><span class="status-pill" :class="{ 'schedule-enabled': row.enabled, disabled: !row.enabled }">{{ row.enabled ? '已启用' : '未启用' }}</span><small>错过触发 {{ row.configuration.misfirePolicy }} · 重叠跳过</small><small>{{ row.configuration.approvalPolicy === 'EACH_RUN' ? '逐次审批' : '时间窗口审批' }}</small><strong v-if="row.blockedReason">{{ row.blockedReason }}</strong></template></el-table-column>
      <!-- @vue-generic {SchedulePlan} -->
      <el-table-column label="操作" min-width="260"><template #default="{ row }"><div class="button-row"><template v-if="can('task:create') && row.ownerId === session?.userId"><el-button link type="primary" :disabled="action.pending.value" @click="editor = { plan: row }">编辑</el-button><el-button link type="primary" :disabled="action.pending.value" @click="toggle(row)">{{ row.enabled ? '停用并撤销批准' : '启用' }}</el-button><el-button link type="danger" :disabled="action.pending.value" @click="deleting = row">删除</el-button></template><el-button link type="primary" @click="approving = row">审批与许可</el-button><el-button link type="primary" @click="history = row">触发历史</el-button></div></template></el-table-column>
      <template #empty><div class="schedule-empty"><el-icon><Calendar /></el-icon><p>{{ updates.pending.value ? '正在读取巡检计划…' : '还没有巡检计划' }}</p><small>配置目标主机、只读命令与执行时间，开始第一次定时巡检。</small><el-button v-if="can('task:create')" type="primary" plain :icon="Plus" @click="editor = { plan: null }">创建巡检计划</el-button></div></template>
    </el-table></div></div>
    <SchedulePlanEditor v-if="editor" :key="editor.plan?.id ?? 'new'" :plan="editor.plan" @close="editor = null" @saved="saved" />
    <ScheduleApproval v-if="approving" :key="approving.id" :plan-id="approving.id" @close="approving = null" @saved="saved" />
    <ScheduledRuns v-if="history" :key="history.id" :plan="history" @close="history = null" />
    <DialogPanel v-if="deleting" title="删除巡检计划" :busy="action.pending.value" @close="deleting = null"><p>确认停止并删除“{{ deleting.configuration.name }}”？历史触发和已开始任务会保留，已开始任务需在任务页面单独请求取消。</p><el-button type="danger" :disabled="action.pending.value" @click="remove">确认删除</el-button><OperationFeedback :failure="action.failure.value" /></DialogPanel>
  </section>
</template>

<style scoped>
.schedule-notice { margin-bottom: 20px; padding: 12px 16px; border-radius: 8px; background: #f5f8ff; color: #596f91; font-size: 12px; }
.schedule-enabled { background: #edf9f3; border-color: #d8eee2; color: #1c7053; }
.schedule-empty { padding: 40px 20px; text-align: center; color: var(--muted); }
.schedule-empty > .el-icon { margin-bottom: 12px; font-size: 30px; color: #8ca9e8; }
.schedule-empty p { margin-bottom: 5px; }
.schedule-empty .el-button { margin-top: 18px; }
</style>
