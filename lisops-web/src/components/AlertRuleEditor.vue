<script setup lang="ts">
// 规则编辑器使用登记系列和乐观锁版本，触发/恢复阈值独立配置迟滞。
import { computed, reactive, ref } from 'vue';
import { request } from '../api/client';
import { metricName, seriesKey } from '../api/metric-display';
import { useOperation } from '../composables/operation';
import type { Agent, AlertRule, AlertRuleRequest, MetricSeries } from '../generated/identity-hosts-api';
import DialogPanel from './DialogPanel.vue';
import OperationFeedback from './OperationFeedback.vue';

const props = defineProps<{ agent: Agent; rule: AlertRule | null; series: MetricSeries[] }>();
const emit = defineEmits<{ close: []; saved: [] }>();
const form = reactive<AlertRuleRequest>(props.rule ? { ...props.rule.configuration } : {
  hostId: props.agent.hostId, agentId: props.agent.id, name: '', metric: props.series[0]?.metric ?? '', dimensions: props.series[0]?.dimensions ?? {},
  triggerOperator: 'GT', triggerThreshold: 80, recoveryOperator: 'LT', recoveryThreshold: 70, severity: 'WARNING', enabled: true, version: 0
});
const selected = ref(seriesKey(form));
const available = computed(() => props.series.filter((series) => seriesKey(series) === selected.value)[0]);
const { pending, failure, execute } = useOperation();

/** 发送创建或带当前版本的更新；冲突保留用户输入供刷新核对。 */
function save(): void {
  if (!available.value && !props.rule) return;
  void execute(async () => {
    const body = { ...form, ...(props.rule ? {} : available.value) };
    await request(`/alert-rules${props.rule ? '/' + props.rule.id : ''}`, 'AlertRule', { method: props.rule ? 'PUT' : 'POST', body });
    emit('saved');
  });
}
</script>

<template>
  <DialogPanel :title="rule ? '编辑告警规则' : '新建告警规则'" :busy="pending" @close="emit('close')">
    <p class="muted">触发需连续 180 秒且至少 13 个有效点；恢复需连续 120 秒且至少 9 点。断点超过 30 秒重置窗口。</p>
    <form class="form-grid" @submit.prevent="save">
      <label>规则名称<input v-model="form.name" required maxlength="128" /></label>
      <label>指标系列<select v-model="selected" required :disabled="!!rule"><option v-for="entry in series" :key="seriesKey(entry)" :value="seriesKey(entry)">{{ metricName(entry.metric) }} {{ entry.dimensions.mount ?? entry.dimensions.device ?? '' }}</option></select></label>
      <label>触发比较<select v-model="form.triggerOperator"><option value="GT">大于</option><option value="GTE">大于等于</option><option value="LT">小于</option><option value="LTE">小于等于</option></select></label>
      <label>触发阈值<input v-model.number="form.triggerThreshold" type="number" step="any" required /></label>
      <label>恢复比较<select v-model="form.recoveryOperator"><option value="LT">小于</option><option value="LTE">小于等于</option><option value="GT">大于</option><option value="GTE">大于等于</option></select></label>
      <label>恢复阈值<input v-model.number="form.recoveryThreshold" type="number" step="any" required /></label>
      <label>严重程度<select v-model="form.severity"><option value="WARNING">警告</option><option value="CRITICAL">严重</option></select></label>
      <label class="checkbox-label"><input v-model="form.enabled" type="checkbox" />启用规则</label>
      <OperationFeedback :failure="failure" /><div class="dialog-actions"><button class="primary" type="submit" :disabled="pending || !form.metric">保存规则</button></div>
    </form>
  </DialogPanel>
</template>
