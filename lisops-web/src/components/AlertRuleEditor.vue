<script setup lang="ts">
// 规则编辑器使用登记系列和乐观锁版本，触发/恢复阈值独立配置迟滞。
import ValidatedForm from './ValidatedForm.vue';
import { computed, reactive, ref } from 'vue';
import { createAlertRule, updateAlertRule } from '../api/alerts';
import { metricName, seriesKey } from '../api/metric-display';
import { useOperation } from '../composables/operation';
import type {
  Agent,
  AlertRule,
  AlertRuleRequest,
  MetricSeries
} from '../generated/identity-hosts-api';
import DialogPanel from './DialogPanel.vue';
import OperationFeedback from './OperationFeedback.vue';

const props = defineProps<{ agent: Agent; rule: AlertRule | null; series: MetricSeries[] }>();
const emit = defineEmits<{ close: []; saved: [] }>();
const form = reactive<AlertRuleRequest>(
  props.rule
    ? { ...props.rule.configuration }
    : {
        hostId: props.agent.hostId,
        agentId: props.agent.id,
        name: '',
        metric: props.series[0]?.metric ?? '',
        dimensions: props.series[0]?.dimensions ?? {},
        triggerOperator: 'GT',
        triggerThreshold: 80,
        recoveryOperator: 'LT',
        recoveryThreshold: 70,
        severity: 'WARNING',
        enabled: true,
        version: 0
      }
);
const selected = ref(seriesKey(form));
const available = computed(
  () => props.series.filter((series) => seriesKey(series) === selected.value)[0]
);
const { pending, failure, execute } = useOperation();

/** 发送创建或带当前版本的更新；冲突保留用户输入供刷新核对。 */
function save(): void {
  if (!available.value && !props.rule) return;
  void execute(async () => {
    const body = { ...form, ...(props.rule ? {} : available.value) };
    if (props.rule) await updateAlertRule(props.rule.id, body);
    else await createAlertRule(body);
    emit('saved');
  });
}
</script>

<template>
  <DialogPanel
    :title="rule ? '编辑告警规则' : '新建告警规则'"
    :busy="pending"
    @close="emit('close')"
  >
    <p class="muted">
      触发需连续 180 秒且至少 13 个有效点；恢复需连续 120 秒且至少 9 点。断点超过 30 秒重置窗口。
    </p>
    <ValidatedForm :model="{ ...form, selected }" class="form-grid" @submit.prevent="save">
      <el-form-item
        label="规则名称"
        prop="name"
        :rules="[
          { required: true, message: '请填写规则名称', trigger: 'change' },
          { max: 128, message: '规则名称最多128个字符', trigger: 'blur' }
        ]"
        ><el-input v-model="form.name" required maxlength="128"
      /></el-form-item>
      <el-form-item
        label="指标系列"
        prop="selected"
        :rules="[{ required: true, message: '请选择指标系列', trigger: 'change' }]"
        ><el-select v-model="selected" required :disabled="!!rule"
          ><el-option
            v-for="entry in series"
            :key="seriesKey(entry)"
            :value="seriesKey(entry)"
            :label="`${metricName(entry.metric)} ${entry.dimensions.mount ?? entry.dimensions.device ?? ''}`" /></el-select
      ></el-form-item>
      <el-form-item label="触发比较" prop="triggerOperator"
        ><el-select v-model="form.triggerOperator"
          ><el-option value="GT" :label="'大于'" /><el-option
            value="GTE"
            :label="'大于等于'" /><el-option value="LT" :label="'小于'" /><el-option
            value="LTE"
            :label="'小于等于'" /></el-select
      ></el-form-item>
      <el-form-item
        label="触发阈值"
        prop="triggerThreshold"
        :rules="[{ required: true, message: '请填写触发阈值', trigger: 'change' }]"
        ><el-input v-model.number="form.triggerThreshold" type="number" step="any" required
      /></el-form-item>
      <el-form-item label="恢复比较" prop="recoveryOperator"
        ><el-select v-model="form.recoveryOperator"
          ><el-option value="LT" :label="'小于'" /><el-option
            value="LTE"
            :label="'小于等于'" /><el-option value="GT" :label="'大于'" /><el-option
            value="GTE"
            :label="'大于等于'" /></el-select
      ></el-form-item>
      <el-form-item
        label="恢复阈值"
        prop="recoveryThreshold"
        :rules="[{ required: true, message: '请填写恢复阈值', trigger: 'change' }]"
        ><el-input v-model.number="form.recoveryThreshold" type="number" step="any" required
      /></el-form-item>
      <el-form-item label="严重程度" prop="severity"
        ><el-select v-model="form.severity"
          ><el-option value="WARNING" :label="'警告'" /><el-option
            value="CRITICAL"
            :label="'严重'" /></el-select
      ></el-form-item>
      <el-checkbox v-model="form.enabled">启用规则</el-checkbox>
      <OperationFeedback :failure="failure" />
      <div class="dialog-actions">
        <el-button
          type="primary"
          class="primary"
          native-type="submit"
          :disabled="pending || !form.metric"
          >保存规则</el-button
        >
      </div>
    </ValidatedForm>
  </DialogPanel>
</template>
