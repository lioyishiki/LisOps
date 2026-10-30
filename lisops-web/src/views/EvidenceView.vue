<script setup lang="ts">
// 诊断证据入口：Java统一授权和归档，浏览器只提交类型、登记源和有界窗口。
import ValidatedForm from '../components/ValidatedForm.vue';
import { ref, shallowRef } from 'vue';
import {
  collectDiagnosticEvidence,
  getEvidenceContent,
  getEvidenceMetadata
} from '../api/evidence';
import { getMetricSeriesSources } from '../api/metrics';
import { metricName, metricOptions, seriesKey } from '../api/metric-display';
import { useOperation } from '../composables/operation';
import { createResponseGeneration } from '../composables/response-generation';
import { useSession } from '../composables/session';
import AgentSelector from '../components/AgentSelector.vue';
import OperationFeedback from '../components/OperationFeedback.vue';
import type {
  Agent,
  DiagnosticQuery,
  DiagnosticQueryResult,
  EvidenceMetadata,
  EvidenceDocument,
  MetricSeries
} from '../generated/identity-hosts-api';

const { can } = useSession();
const agent = shallowRef<Agent | null>(null);
const queryType = ref<DiagnosticQuery['queryType']>('HOST_SUMMARY');
const sourceId = ref('');
const windowMinutes = ref(5);
const limit = ref(100);
const sampleWindowMs = ref(500);
const series = shallowRef<MetricSeries[]>([]);
const selectedSeries = ref('');
const result = shallowRef<DiagnosticQueryResult | null>(null);
const metadata = shallowRef<EvidenceMetadata | null>(null);
const document = shallowRef<EvidenceDocument | null>(null);
const reference = ref('');
const action = useOperation();
const setup = useOperation();
const responses = createResponseGeneration();

/** 切换主机立即清除证据，旧来源不得混入新主机查询。 */
function selectAgent(next: Agent | null): void {
  responses.invalidate();
  agent.value = next;
  series.value = [];
  selectedSeries.value = '';
  clearEvidence();
  if (next && can('metric:read')) void setup.execute(loadSeries);
}

/** 从目录及登记映射中建立可选指标，不向用户开放任意表达式。 */
async function loadSeries(): Promise<void> {
  const current = agent.value;
  const expected = responses.current();
  if (!current) return;
  const { catalog, registrations } = await getMetricSeriesSources(current.hostId, current.id);
  if (!responses.isCurrent(expected)) return;
  series.value = metricOptions(catalog, registrations);
  selectedSeries.value = series.value[0] ? seriesKey(series.value[0]) : '';
}

/** 清除之前的查询与内容，不在新请求失败时冒充本次取得的证据。 */
function clearEvidence(): void {
  result.value = null;
  metadata.value = null;
  document.value = null;
}

/** 构造有限工具参数；进程、日志和指标的参数不会互相混用。 */
function query(): DiagnosticQuery | null {
  if (!agent.value) return null;
  const end = new Date();
  const start = new Date(end.getTime() - windowMinutes.value * 60_000);
  if (queryType.value === 'METRICS') {
    const selected = series.value.find((entry) => seriesKey(entry) === selectedSeries.value);
    return selected
      ? {
          queryType: 'METRICS',
          metrics: {
            agentId: agent.value.id,
            series: [selected],
            from: start.toISOString(),
            to: end.toISOString(),
            stepSeconds: 15,
            aggregation: 'RAW'
          }
        }
      : null;
  }
  if (queryType.value === 'PROCESS_SNAPSHOT')
    return {
      queryType: queryType.value,
      collection: {
        evidenceType: 'PROCESS_SNAPSHOT',
        limit: Math.min(limit.value, 100),
        sampleWindowMs: sampleWindowMs.value
      }
    };
  if (queryType.value === 'LOG_WINDOW')
    return {
      queryType: queryType.value,
      collection: {
        evidenceType: 'LOG_WINDOW',
        sourceId: sourceId.value,
        start: start.toISOString(),
        end: end.toISOString(),
        limit: limit.value
      }
    };
  return {
    queryType: queryType.value,
    ...(queryType.value === 'RECENT_CHANGES'
      ? { from: start.toISOString(), to: end.toISOString() }
      : {})
  };
}

/** 经Java执行只读查询并读取归档对象，来源缺失时明确保留不可用结果。 */
function collect(): void {
  void action.execute(async () => {
    const current = agent.value;
    const body = query();
    const expected = responses.current();
    if (!current || !body) return;
    clearEvidence();
    const response = await collectDiagnosticEvidence(current.hostId, body);
    if (!responses.isCurrent(expected)) return;
    result.value = response;
    if (response.evidence) {
      metadata.value = response.evidence;
      reference.value = response.evidence.evidenceId;
      await readContent(response.evidence.evidenceId, expected);
    }
  });
}

/** 每次内容读取重新授权并由服务端校验哈希和七天有效期，不使用对象存储直链。 */
async function readContent(id: string, expected: number): Promise<void> {
  const content = await getEvidenceContent(id);
  if (responses.isCurrent(expected)) document.value = content;
}

/** 按证据标识重新读取不可变快照，过期、撤权和篡改均通过安全错误展示。 */
function readReference(): void {
  void action.execute(async () => {
    clearEvidence();
    const expected = responses.current();
    const record = await getEvidenceMetadata(reference.value);
    if (!responses.isCurrent(expected)) return;
    metadata.value = record;
    await readContent(record.evidenceId, expected);
  });
}
</script>

<template>
  <section>
    <header class="page-heading">
      <div>
        <p class="eyebrow">DIAGNOSTIC EVIDENCE</p>
        <h1>只读诊断证据</h1>
        <p class="muted">
          获取主机摘要、已确认指标、进程、指定日志和平台实际变更。证据保存七天，可按标识重读。
        </p>
      </div>
    </header>
    <AgentSelector :disabled="action.pending.value || setup.pending.value" @select="selectAgent" />
    <OperationFeedback :failure="setup.failure.value" />
    <ValidatedForm
      :model="{ queryType, windowMinutes, selectedSeries, sourceId, limit, sampleWindowMs }"
      v-if="agent"
      class="card form-grid"
      @submit.prevent="collect"
    >
      <el-form-item label="证据来源" prop="queryType"
        ><el-select v-model="queryType" :disabled="action.pending.value"
          ><el-option value="HOST_SUMMARY" :label="'主机摘要'" /><el-option
            value="METRICS"
            :disabled="!can('metric:read')"
            :label="'VM 已确认指标'" /><el-option
            value="PROCESS_SNAPSHOT"
            :label="'进程快照'" /><el-option value="LOG_WINDOW" :label="'登记日志片段'" /><el-option
            value="RECENT_CHANGES"
            :label="'平台操作变更'" /><el-option
            value="TASK_RESULTS"
            :label="'任务结果（当前不可用）'" /></el-select
      ></el-form-item>
      <el-form-item
        v-if="['METRICS', 'LOG_WINDOW', 'RECENT_CHANGES'].includes(queryType)"
        label="时间窗（分钟）"
        prop="windowMinutes"
        :rules="[
          { required: true, message: '请填写时间窗（分钟）', trigger: 'change' },
          { min: 1, type: 'number', message: '时间窗（分钟）至少1', trigger: 'blur' },
          { max: 15, type: 'number', message: '时间窗（分钟）最多15', trigger: 'blur' }
        ]"
        ><el-input v-model.number="windowMinutes" type="number" min="1" max="15" required
      /></el-form-item>
      <el-form-item
        v-if="queryType === 'METRICS'"
        label="指标系列"
        prop="selectedSeries"
        :rules="[{ required: true, message: '请选择指标系列', trigger: 'change' }]"
        ><el-select v-model="selectedSeries" required
          ><el-option
            v-for="entry in series"
            :key="seriesKey(entry)"
            :value="seriesKey(entry)"
            :label="`${metricName(entry.metric)} ${entry.dimensions.mount ?? entry.dimensions.device ?? ''}`" /></el-select
      ></el-form-item>
      <el-form-item
        v-if="queryType === 'LOG_WINDOW'"
        label="已登记日志源 ID"
        prop="sourceId"
        :rules="[
          { required: true, message: '请填写已登记日志源 ID', trigger: 'change' },
          { max: 64, message: '已登记日志源 ID最多64个字符', trigger: 'blur' },
          {
            pattern: '^(?:[a-z][a-z0-9_]{0,63})$',
            message: '已登记日志源 ID格式不符合要求',
            trigger: 'blur'
          }
        ]"
        ><el-input
          v-model="sourceId"
          required
          pattern="[a-z][a-z0-9_]{0,63}"
          maxlength="64"
        /><small>仅能选择探针显式配置的日志源。</small></el-form-item
      >
      <el-form-item
        v-if="queryType === 'PROCESS_SNAPSHOT' || queryType === 'LOG_WINDOW'"
        label="最多条数"
        prop="limit"
        :rules="[
          { required: true, message: '请填写最多条数', trigger: 'change' },
          { min: 1, type: 'number', message: '最多条数至少1', trigger: 'blur' },
          {
            max: queryType === 'PROCESS_SNAPSHOT' ? 100 : 200,
            type: 'number',
            message: '最多条数超过当前来源上限',
            trigger: 'blur'
          }
        ]"
        ><el-input
          v-model.number="limit"
          type="number"
          min="1"
          :max="queryType === 'PROCESS_SNAPSHOT' ? 100 : 200"
          required
      /></el-form-item>
      <el-form-item
        v-if="queryType === 'PROCESS_SNAPSHOT'"
        label="CPU 双采样间隔（毫秒）"
        prop="sampleWindowMs"
        :rules="[
          { required: true, message: '请填写CPU 双采样间隔（毫秒）', trigger: 'change' },
          { min: 250, type: 'number', message: 'CPU 双采样间隔（毫秒）至少250', trigger: 'blur' },
          { max: 1000, type: 'number', message: 'CPU 双采样间隔（毫秒）最多1000', trigger: 'blur' }
        ]"
        ><el-input v-model.number="sampleWindowMs" type="number" min="250" max="1000" required
      /></el-form-item>
      <div>
        <el-button
          type="primary"
          native-type="submit"
          class="primary"
          :disabled="action.pending.value || setup.pending.value"
          >{{ action.pending.value ? '正在采集与归档…' : '获取证据' }}</el-button
        >
      </div>
      <p class="fine-print">
        单用户与单主机各最多一个在途请求、每分钟最多六次。日志最多 200 行 / 64 KiB；进程 CPU
        以整机容量归一化，不读取命令行或环境变量。
      </p>
    </ValidatedForm>
    <ValidatedForm :model="{ reference }" class="card filter-row" @submit.prevent="readReference"
      ><el-form-item
        class="series-select"
        label="已有证据 ID"
        prop="reference"
        :rules="[
          { required: true, message: '请填写已有证据 ID', trigger: 'change' },
          { max: 36, message: '已有证据 ID最多36个字符', trigger: 'blur' },
          { pattern: '^(?:[a-f0-9-]{36})$', message: '已有证据 ID格式不符合要求', trigger: 'blur' }
        ]"
        ><el-input
          v-model="reference"
          required
          pattern="[a-f0-9-]{36}"
          maxlength="36" /></el-form-item
      ><el-button native-type="submit" :disabled="action.pending.value"
        >重新读取引用</el-button
      ></ValidatedForm
    >
    <OperationFeedback :failure="action.failure.value" />
    <p v-if="result && result.status !== 'AVAILABLE'" class="stale-notice" role="status">
      证据不足：{{ result.status }} · {{ result.reason }}
    </p>
    <article v-if="metadata" class="card">
      <h2>归档来源与完整性</h2>
      <dl class="detail-grid">
        <dt>证据 ID</dt>
        <dd class="mono break-anywhere">{{ metadata.evidenceId }}</dd>
        <dt>主机</dt>
        <dd>{{ metadata.hostId }}</dd>
        <dt>来源</dt>
        <dd>{{ metadata.source }} · {{ metadata.evidenceType }}</dd>
        <dt>采集时刻</dt>
        <dd>{{ new Date(metadata.collectedAt).toLocaleString() }}</dd>
        <dt>平台接收</dt>
        <dd>{{ new Date(metadata.receivedAt).toLocaleString() }}</dd>
        <dt>读取截止</dt>
        <dd>{{ new Date(metadata.expiresAt).toLocaleString() }}</dd>
        <dt>SHA-256</dt>
        <dd class="mono break-anywhere">{{ metadata.sha256 }}</dd>
        <dt>大小 / 质量</dt>
        <dd>
          {{ metadata.objectSize }} 字节 · {{ metadata.truncated ? '已截断' : '未截断' }} ·
          {{ metadata.quality.join('、') || '正常' }}
        </dd>
      </dl>
    </article>
    <article v-if="document" class="card">
      <h2>冻结证据内容</h2>
      <p :class="document.status === 'AVAILABLE' ? 'fine-print' : 'stale-notice'">
        {{ document.status }} · {{ document.reason }}。此快照仅作为诊断引用，图表和告警仍以 VM
        为数值来源。
      </p>
      <pre class="evidence-json">{{ JSON.stringify(document.content, null, 2) }}</pre>
    </article>
  </section>
</template>
