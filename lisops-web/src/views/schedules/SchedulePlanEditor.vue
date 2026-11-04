<script setup lang="ts">
// 编辑器使用授权探针和服务端目录，不接受任意主机ID、脚本或可执行路径。
import { onMounted, ref, shallowRef, watch } from 'vue';
import { createSchedulePlan, previewSchedule, updateSchedulePlan } from '../../api/schedules';
import { listTaskCommands } from '../../api/tasks';
import { useOperation } from '../../composables/operation';
import type { Agent, ScheduleConfiguration, SchedulePlan, SchedulePreview, TaskCommandCatalog } from '../../generated/identity-hosts-api';
import AgentSelector from '../../components/AgentSelector.vue';
import DialogPanel from '../../components/DialogPanel.vue';
import OperationFeedback from '../../components/OperationFeedback.vue';
import ValidatedForm from '../../components/ValidatedForm.vue';

const props = defineProps<{ plan: SchedulePlan | null }>();
const emit = defineEmits<{ close: []; saved: [] }>();
const action = useOperation();
const commands = shallowRef<TaskCommandCatalog>([]);
const preview = shallowRef<SchedulePreview | null>(null);
const candidate = shallowRef<Agent | null>(null);
const configuration = ref<ScheduleConfiguration>(props.plan ? structuredClone(props.plan.configuration) : {
  name: '', hostIds: [], commandId: 'id', parameters: { args: [] }, timeoutSeconds: 30,
  cron: '0 * * * * ?', zoneId: 'Asia/Shanghai', tzdbVersion: '',
  misfirePolicy: 'SKIP', overlapPolicy: 'SKIP', approvalPolicy: 'EACH_RUN'
});
watch(() => [configuration.value.cron, configuration.value.zoneId], () => {
  preview.value = null; configuration.value.tzdbVersion = '';
});

/** 候选仅来自授权探针列表，Windows不能加入执行计划。 */
function chooseAgent(agent: Agent | null): void { candidate.value = agent; }
/** 保留明确且去重的主机清单，首版最多十一台。 */
function addHost(): void {
  const agent = candidate.value;
  if (!agent?.platform.startsWith('linux') || configuration.value.hostIds.includes(agent.hostId) || configuration.value.hostIds.length >= 11) return;
  configuration.value.hostIds = [...configuration.value.hostIds, agent.hostId];
}
/** 命令变化后使用服务端目录中的固定参数，不沿用另一个命令的argv。 */
function chooseCommand(): void {
  const command = commands.value.find((entry) => entry.id === configuration.value.commandId);
  if (command) configuration.value.parameters = { args: command.arguments };
}
/** 预览返回实际tzdb版本，保存前的解析与后台实际触发共用同一实现。 */
function showPreview(): void {
  void action.execute(async () => {
    const { cron, zoneId } = configuration.value;
    const next = await previewSchedule({ cron, zoneId });
    if (cron !== configuration.value.cron || zoneId !== configuration.value.zoneId) return;
    preview.value = next; configuration.value.tzdbVersion = next.tzdbVersion;
  });
}
/** 保存总是停用新版本，旧批准不能因为页面仍打开而继续复用。 */
function save(): void {
  void action.execute(async () => {
    if (!preview.value || !configuration.value.hostIds.length) return;
    const request = { configuration: configuration.value, version: props.plan?.version ?? 0 };
    if (props.plan) await updateSchedulePlan(props.plan.id, request); else await createSchedulePlan(request);
    emit('saved');
  });
}
onMounted(() => action.execute(async () => { commands.value = (await listTaskCommands()).filter((command) => command.readOnly && command.safeRetry); }));
</script>

<template>
  <DialogPanel :title="plan ? '编辑巡检计划（保存后需重新审批）' : '新建巡检计划'" :busy="action.pending.value" @close="emit('close')">
    <OperationFeedback :failure="action.failure.value" />
    <AgentSelector :disabled="action.pending.value" @select="chooseAgent" />
    <el-button :disabled="!candidate || !candidate.platform.startsWith('linux') || configuration.hostIds.length >= 11 || action.pending.value" @click="addHost">加入当前Linux主机（最多11台）</el-button>
    <ul><li v-for="hostId in configuration.hostIds" :key="hostId">{{ hostId }} <el-button link :disabled="action.pending.value" @click="configuration.hostIds = configuration.hostIds.filter((id) => id !== hostId)">移除</el-button></li></ul>
    <ValidatedForm :model="configuration" @submit.prevent="save">
      <el-form-item label="计划名称" prop="name" :rules="[{ required: true, whitespace: true, message: '请输入名称' }]"><el-input v-model="configuration.name" maxlength="128" :disabled="action.pending.value" /></el-form-item>
      <el-form-item label="只读、安全重试命令" prop="commandId"><el-select v-model="configuration.commandId" :disabled="action.pending.value" @change="chooseCommand"><el-option v-for="command in commands" :key="command.id" :value="command.id" :label="`${command.id} ${command.arguments.join(' ')}`" /></el-select></el-form-item>
      <p class="fine-print">固定参数：{{ JSON.stringify(configuration.parameters) }}</p>
      <el-form-item label="执行超时（秒）" prop="timeoutSeconds"><el-input-number v-model="configuration.timeoutSeconds" :min="1" :max="300" :disabled="action.pending.value" /></el-form-item>
      <el-form-item label="Quartz六字段Cron（秒 分 时 日 月 周）" prop="cron" :rules="[{ required: true, message: '请输入Cron' }]"><el-input v-model="configuration.cron" :disabled="action.pending.value" /></el-form-item>
      <p class="fine-print">日和周恰有一个为?；数字星期SUN=1；最小间隔60秒；暂不支持L/W/#。</p>
      <el-form-item label="IANA时区" prop="zoneId" :rules="[{ required: true, message: '请输入IANA时区' }]"><el-input v-model="configuration.zoneId" :disabled="action.pending.value" /></el-form-item>
      <el-form-item label="漏触发策略" prop="misfirePolicy"><el-select v-model="configuration.misfirePolicy"><el-option value="SKIP" label="跳过漏触发" /><el-option value="FIRE_ONCE_NOW" label="最近15分钟内最新一次" /></el-select></el-form-item>
      <p class="fine-print">重叠策略固定为SKIP；未确认终止的旧执行会阻止同计划同主机的新执行。</p>
      <el-form-item label="审批策略" prop="approvalPolicy"><el-select v-model="configuration.approvalPolicy"><el-option value="EACH_RUN" label="逐次审批（精确UTC时刻）" /><el-option value="FIXED_PLAN_WINDOW" label="固定内容窗口（最长24小时）" /></el-select></el-form-item>
      <el-button :disabled="action.pending.value" @click="showPreview">预览下5次触发</el-button>
      <template v-if="preview"><p>IANA {{ preview.zoneId }} · tzdb {{ preview.tzdbVersion }}</p><ol><li v-for="occurrence in preview.occurrences" :key="occurrence.scheduledAtUtc">UTC {{ occurrence.scheduledAtUtc }}<br />本地 {{ occurrence.localTime }} · offset {{ occurrence.offset }}</li></ol></template>
      <p class="fine-print">春季不存在的本地时刻跳过；秋季重复时刻只触发较早UTC一次。</p>
      <el-button native-type="submit" type="primary" :disabled="action.pending.value || !preview || !configuration.hostIds.length">保存为停用计划</el-button>
    </ValidatedForm>
  </DialogPanel>
</template>
