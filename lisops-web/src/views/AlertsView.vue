<script setup lang="ts">
// 告警工作台按授权主机查询生命周期，规则维护和人工确认分别受动作权限约束。
import { ref, shallowRef } from 'vue';
import { request, queryString } from '../api/client';
import { metricName, metricOptions } from '../api/metric-display';
import AgentSelector from '../components/AgentSelector.vue';
import AlertRuleEditor from '../components/AlertRuleEditor.vue';
import AlertDetail from '../components/AlertDetail.vue';
import DialogPanel from '../components/DialogPanel.vue';
import PageControls from '../components/PageControls.vue';
import OperationFeedback from '../components/OperationFeedback.vue';
import { useLiveRefresh } from '../composables/live-refresh';
import { useOperation } from '../composables/operation';
import { useSession } from '../composables/session';
import type { Agent, AlertRule, AlertRules, AlertPage, AlertNotificationPage, MetricSeries } from '../generated/identity-hosts-api';

const { can } = useSession();
const agent = shallowRef<Agent | null>(null);
const rules = shallowRef<AlertRules>([]);
const alerts = shallowRef<AlertPage>({ items: [], page: 1, size: 20, total: 0 });
const notifications = shallowRef<AlertNotificationPage>({ items: [], page: 1, size: 20, total: 0 });
const availableSeries = shallowRef<MetricSeries[]>([]);
const status = ref('');
const page = ref(1);
const detail = ref<string | null>(null);
const editor = shallowRef<{ rule: AlertRule | null } | null>(null);
const deleting = shallowRef<AlertRule | null>(null);
const action = useOperation();
const updates = useLiveRefresh(load);
let generation = 0;

/** 切换资源时使旧异步读取失效，清除原主机列表和编辑上下文。 */
function selectAgent(next: Agent | null): void {
  generation += 1;
  agent.value = next; rules.value = []; alerts.value = { items: [], page: 1, size: 20, total: 0 };
  availableSeries.value = []; editor.value = null; deleting.value = null; detail.value = null; page.value = 1;
  updates.refresh();
}

/** 读取主机告警、规则和用户通知，异步完成后核对原始资源代次。 */
async function load(): Promise<void> {
  const current = agent.value;
  const expected = generation;
  if (!current) return;
  const [nextRules, nextAlerts, nextNotifications] = await Promise.all([
    request('/alert-rules' + queryString({ hostId: current.hostId }), 'AlertRules'),
    request('/alerts' + queryString({ hostId: current.hostId, status: status.value, page: page.value, size: 20 }), 'AlertPage'),
    request('/notifications?size=20', 'AlertNotificationPage')
  ]);
  if (expected !== generation) return;
  rules.value = nextRules; alerts.value = nextAlerts; notifications.value = nextNotifications;
}

/** 规则编辑只使用服务器登记系列，已有规则保留原不可变绑定。 */
function editRule(rule: AlertRule | null): void {
  void action.execute(async () => {
    const current = agent.value;
    const expected = generation;
    if (!current) return;
    const [catalog, registrations] = await Promise.all([
      request('/metrics/catalog', 'MetricCatalog'),
      request(`/hosts/${current.hostId}/metrics/registrations?agentId=${rule?.configuration.agentId ?? current.id}`, 'MetricRegistrations')
    ]);
    if (expected !== generation) return;
    availableSeries.value = metricOptions(catalog, registrations);
    editor.value = { rule };
  });
}

/** 规则修改采用版本锁，刷新后保留冲突结果而不覆盖他人更新。 */
function toggleRule(rule: AlertRule): void {
  void action.execute(async () => {
    await request(`/alert-rules/${rule.id}`, 'AlertRule', { method: 'PUT', body: { ...rule.configuration, enabled: !rule.configuration.enabled } });
    updates.refresh();
  });
}

/** 明确确认后按当前版本逻辑删除规则，服务端保留历史告警引用。 */
function removeRule(): void {
  void action.execute(async () => {
    if (!deleting.value) return;
    await request(`/alert-rules/${deleting.value.id}?version=${deleting.value.configuration.version}`, 'NullResult', { method: 'DELETE' });
    deleting.value = null; updates.refresh();
  });
}

/** 筛选和翻页变化使旧读取失效，避免旧分页响应回填。 */
function filter(nextPage = 1): void { generation += 1; page.value = nextPage; updates.refresh(); }
</script>

<template>
  <section>
    <header class="page-heading"><div><p class="eyebrow">ALERTS & NOTIFICATIONS</p><h1>告警与规则</h1><p class="muted">基于已确认且质量合格的实时观测评估，补传不补发历史告警。</p></div><button :disabled="updates.pending.value" @click="updates.refresh">刷新</button></header>
    <AgentSelector :disabled="action.pending.value" @select="selectAgent" />
    <OperationFeedback :failure="updates.failure.value" /><OperationFeedback :failure="action.failure.value" />
    <p v-if="updates.stale.value" class="stale-notice" role="status">当前告警列表陈旧或正在查询。</p>
    <template v-if="agent">
      <div class="card"><header class="panel-heading"><h2>阈值规则</h2><button v-if="can('alert:write') && can('metric:read')" :disabled="action.pending.value" @click="editRule(null)">新建规则</button></header>
        <div class="table-scroll"><table><thead><tr><th>名称 / 系列</th><th>触发</th><th>恢复</th><th>版本 / 状态</th><th>操作</th></tr></thead><tbody><tr v-for="rule in rules" :key="rule.id"><td>{{ rule.configuration.name }}<small>{{ metricName(rule.configuration.metric) }} {{ rule.configuration.dimensions.mount ?? rule.configuration.dimensions.device ?? '' }}</small></td><td>{{ rule.configuration.triggerOperator }} {{ rule.configuration.triggerThreshold }} · 180 秒</td><td>{{ rule.configuration.recoveryOperator }} {{ rule.configuration.recoveryThreshold }} · 120 秒</td><td>v{{ rule.configuration.version }} · {{ rule.configuration.enabled ? '启用' : '停用' }}</td><td><div v-if="can('alert:write')" class="button-row"><button v-if="can('metric:read')" :disabled="action.pending.value" @click="editRule(rule)">编辑</button><button :disabled="action.pending.value" @click="toggleRule(rule)">{{ rule.configuration.enabled ? '停用' : '启用' }}</button><button class="danger-link" @click="deleting = rule">删除</button></div></td></tr><tr v-if="!rules.length"><td colspan="5">此主机尚无规则。</td></tr></tbody></table></div>
      </div>
      <div class="card"><form class="filter-row" @submit.prevent="filter()"><h2>告警生命周期</h2><label>状态<select v-model="status"><option value="">全部</option><option value="FIRING">触发中</option><option value="ACKNOWLEDGED">已确认</option><option value="RESOLVED">已恢复</option></select></label><button type="submit">筛选</button></form>
        <div class="table-scroll"><table><thead><tr><th>类型</th><th>级别 / 状态</th><th>开始</th><th>恢复</th><th>详情</th></tr></thead><tbody><tr v-for="alert in alerts.items" :key="alert.id"><td>{{ alert.kind === 'THRESHOLD' ? '阈值异常' : '无数据' }}</td><td>{{ alert.severity }} · {{ alert.status }}</td><td>{{ new Date(alert.startedAt).toLocaleString() }}</td><td>{{ alert.resolvedAt ? new Date(alert.resolvedAt).toLocaleString() : '—' }}</td><td><button class="text-link" @click="detail = alert.id">查看时间线与证据</button></td></tr><tr v-if="!alerts.items.length"><td colspan="5">此筛选下没有告警。</td></tr></tbody></table></div>
        <PageControls :page="alerts.page" :size="alerts.size" :total="alerts.total" :pending="updates.pending.value" @page="filter" />
      </div>
      <div class="card"><h2>最近站内通知</h2><p class="fine-print">显示当前用户可见主机的最近 20 条通知。</p><ul><li v-for="notice in notifications.items" :key="notice.id">{{ new Date(notice.occurredAt).toLocaleString() }} · {{ notice.eventType }} · 主机 {{ notice.hostId }} <button class="text-link" @click="detail = notice.alertId">查看告警</button></li></ul><p v-if="!notifications.items.length" class="muted">暂无通知。</p></div>
    </template>
    <AlertRuleEditor v-if="editor && agent" :agent="agent" :rule="editor.rule" :series="availableSeries" @close="editor = null" @saved="editor = null; updates.refresh()" />
    <AlertDetail v-if="detail" :key="detail" :alert-id="detail" @close="detail = null; updates.refresh()" />
    <DialogPanel v-if="deleting" title="删除告警规则" :busy="action.pending.value" @close="deleting = null"><p>确定删除规则“{{ deleting.configuration.name }}”？该规则将停止评估，历史告警保留。</p><button class="danger-button" :disabled="action.pending.value" @click="removeRule">确认删除</button><OperationFeedback :failure="action.failure.value" /></DialogPanel>
  </section>
</template>
