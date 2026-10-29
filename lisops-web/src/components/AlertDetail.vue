<script setup lang="ts">
// 告警详情保留触发规则版本和生命周期时间线，数值证据仍从受控 VM 查询取得。
import { shallowRef } from 'vue';
import { acknowledgeAlert, getAlert, getAlertEvidence, retryAlertDelivery } from '../api/alerts';
import { queryMetrics } from '../api/metrics';
import { metricName } from '../api/metric-display';
import { useLiveRefresh } from '../composables/live-refresh';
import { useOperation } from '../composables/operation';
import { useSession } from '../composables/session';
import type {
  AlertRecord,
  AlertEvidence,
  MetricQueryResult
} from '../generated/identity-hosts-api';
import DialogPanel from './DialogPanel.vue';
import OperationFeedback from './OperationFeedback.vue';
import MetricChart from './MetricChart.vue';

const props = defineProps<{ alertId: string }>();
const emit = defineEmits<{ close: [] }>();
const { can } = useSession();
const alert = shallowRef<AlertRecord | null>(null);
const evidence = shallowRef<AlertEvidence | null>(null);
const observations = shallowRef<MetricQueryResult | null>(null);
const updates = useLiveRefresh(load);
const action = useOperation();
const values = useOperation();
const deliveryMessage = shallowRef('');

/** 每次读取重新授权，详情刷新不会从告警数据库补造任何观测值。 */
async function load(): Promise<void> {
  const [current, reference] = await Promise.all([
    getAlert(props.alertId),
    getAlertEvidence(props.alertId)
  ]);
  alert.value = current;
  evidence.value = reference;
}

/** 人工确认与自动恢复独立，重复点击由服务端幂等处理。 */
function acknowledge(): void {
  void action.execute(async () => {
    alert.value = await acknowledgeAlert(props.alertId);
    updates.refresh();
  });
}

/** 仅重新安排已耗尽的投递项，保留事件身份，避免生成新的逻辑通知。 */
function retryDelivery(): void {
  deliveryMessage.value = '';
  void action.execute(async () => {
    const resumed = await retryAlertDelivery(props.alertId);
    deliveryMessage.value = `已恢复 ${resumed.publishEvents} 项发布和 ${resumed.consumeEvents} 项消费；通知仍需等待交付。`;
    updates.refresh();
  });
}

/** 按服务器生成的限定系列和窗口重新查询，引用过期或无权限时不回退到影子存储。 */
function queryValues(): void {
  void values.execute(async () => {
    observations.value = null;
    if (alert.value && evidence.value?.metricQuery)
      observations.value = await queryMetrics(alert.value.hostId, evidence.value.metricQuery);
  });
}
</script>

<template>
  <DialogPanel title="告警详情" :busy="action.pending.value" @close="emit('close')">
    <OperationFeedback :failure="updates.failure.value" /><OperationFeedback
      :failure="action.failure.value"
    />
    <p v-if="updates.stale.value" class="stale-notice">详情数据陈旧，请刷新确认当前状态。</p>
    <template v-if="alert && evidence">
      <p>
        <strong>{{ alert.kind === 'THRESHOLD' ? '阈值告警' : '无数据告警' }}</strong> ·
        {{ alert.status }} · {{ alert.severity }}
      </p>
      <dl class="detail-grid">
        <dt>规则</dt>
        <dd>{{ evidence.ruleAtTrigger.configuration.name }} · v{{ alert.ruleVersion }}</dd>
        <dt>指标</dt>
        <dd>{{ metricName(evidence.ruleAtTrigger.configuration.metric) }}</dd>
        <dt>来源</dt>
        <dd>{{ evidence.source }}</dd>
        <dt>开始</dt>
        <dd>{{ new Date(alert.startedAt).toLocaleString() }}</dd>
        <dt>恢复</dt>
        <dd>{{ alert.resolvedAt ? new Date(alert.resolvedAt).toLocaleString() : '尚未恢复' }}</dd>
        <dt>确认</dt>
        <dd>
          {{ alert.acknowledgedAt ? new Date(alert.acknowledgedAt).toLocaleString() : '尚未确认' }}
        </dd>
        <dt>原因</dt>
        <dd>{{ alert.reason }}</dd>
      </dl>
      <el-button
        v-if="can('alert:acknowledge') && !alert.acknowledgedAt"
        :disabled="action.pending.value"
        @click="acknowledge"
        >确认已知悉</el-button
      >
      <el-button v-if="can('alert:write')" :disabled="action.pending.value" @click="retryDelivery"
        >恢复投递</el-button
      >
      <p v-if="deliveryMessage" role="status">{{ deliveryMessage }}</p>
      <h3>生命周期时间线</h3>
      <ol>
        <li v-for="event in evidence.events" :key="event.eventId">
          {{ new Date(event.occurredAt).toLocaleString() }} · {{ event.eventType }}
        </li>
      </ol>
      <p class="fine-print">人工确认表示已知悉；无数据、离线或查询不可用不会自动恢复阈值异常。</p>
      <p v-if="!evidence.rawAvailable" class="stale-notice">
        原始指标引用已超出七天保留窗口，无法复查原始数值。
      </p>
      <el-button
        v-else-if="can('metric:read')"
        :disabled="values.pending.value"
        @click="queryValues"
        >从 VM 复查指标证据</el-button
      >
      <OperationFeedback :failure="values.failure.value" />
      <template v-if="observations && evidence.metricQuery"
        ><MetricChart
          v-for="series in observations.series"
          :key="series.series.metric"
          :series="series"
          :from="Date.parse(evidence.metricQuery.from)"
          :to="Date.parse(evidence.metricQuery.to)"
          :step-seconds="evidence.metricQuery.stepSeconds"
          :stale="updates.stale.value"
      /></template>
    </template>
  </DialogPanel>
</template>
