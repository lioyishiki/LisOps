<script setup lang="ts">
// 审计查询入口：按关联信息筛选事件、分页查看并导出当前页。
import ValidatedForm from '../components/ValidatedForm.vue';
import { onMounted, reactive, ref, shallowRef } from 'vue';
import { listAuditEvents } from '../api/audit';
import { downloadAuditPage } from '../api/audit-export';
import OperationFeedback from '../components/OperationFeedback.vue';
import PageControls from '../components/PageControls.vue';
import { useOperation } from '../composables/operation';
import { useSession } from '../composables/session';
import type { AuditPage } from '../generated/identity-hosts-api';

const { pending, failure, success, execute } = useOperation();
const { can } = useSession();
const events = shallowRef<AuditPage>({ items: [], total: 0, page: 1, size: 20 });
const page = ref(1);
const filters = reactive({ traceId: '', action: '', outcome: '', actorId: '' });
const outcomes: Record<string, string> = { SUCCESS: '成功', DENIED: '拒绝', FAILURE: '失败' };

/** 按当前审计筛选条件与页码查询事件记录。 */
async function loadEvents(): Promise<void> {
  events.value = await listAuditEvents({ ...filters, page: page.value, size: 20 });
}
onMounted(() => execute(loadEvents));

/** 应用当前筛选条件，并从第一页重新读取列表。 */
function applyFilters(): void {
  page.value = 1;
  void execute(loadEvents);
}

/** 切换列表页码，并按照当前筛选条件重新查询。 */
function changePage(nextPage: number): void {
  page.value = nextPage;
  void execute(loadEvents);
}

/** 导出当前筛选条件下的这一页审计记录，并反馈下载结果。 */
function exportPage(): void {
  void execute(async () => {
    await downloadAuditPage({ ...filters, page: page.value, size: 20 });
    success.value = '当前页审计记录已导出为 JSON 文件。';
  });
}
</script>

<template>
  <section>
    <header class="page-heading">
      <div>
        <p class="eyebrow">ACTIVITY HISTORY</p>
        <h1>审计记录</h1>
        <p class="muted">查询身份、资产、授权与凭证操作的结果，通过链路编号定位请求。</p>
      </div>
    </header>
    <div class="card">
      <ValidatedForm :model="filters" class="filter-row" @submit.prevent="applyFilters">
        <el-form-item
          label="动作"
          prop="action"
          :rules="[
            { max: 64, message: '动作最多64个字符', trigger: 'blur' },
            {
              pattern: '^(?:[a-zA-Z0-9:_.-]{1,64})$',
              message: '动作格式不符合要求',
              trigger: 'blur'
            }
          ]"
          ><el-input
            v-model="filters.action"
            placeholder="动作名称"
            maxlength="64"
            pattern="[a-zA-Z0-9:_.-]{1,64}" /></el-form-item
        ><el-form-item label="结果" prop="outcome"
          ><el-select v-model="filters.outcome">
            <el-option value="" :label="'全部结果'" />
            <el-option value="SUCCESS" :label="'成功'" />
            <el-option value="DENIED" :label="'拒绝'" />
            <el-option value="FAILURE" :label="'失败'" /> </el-select></el-form-item
        ><el-form-item
          label="链路编号"
          prop="traceId"
          :rules="[
            { max: 32, message: '链路编号最多32个字符', trigger: 'blur' },
            { pattern: '^(?:[0-9a-f]{32})$', message: '链路编号格式不符合要求', trigger: 'blur' }
          ]"
          ><el-input
            v-model="filters.traceId"
            placeholder="traceId"
            maxlength="32"
            pattern="[0-9a-f]{32}" /></el-form-item
        ><el-form-item
          label="操作者编号"
          prop="actorId"
          :rules="[
            {
              pattern: '^(?:[0-9a-fA-F-]{36})$',
              message: '操作者编号格式不符合要求',
              trigger: 'blur'
            }
          ]"
          ><el-input
            v-model="filters.actorId"
            placeholder="用户 ID（十进制）"
            pattern="[0-9a-fA-F-]{36}" /></el-form-item
        ><el-button native-type="submit" :disabled="pending">查询</el-button
        ><el-button native-type="button" :disabled="pending" @click="execute(loadEvents)"
          >刷新</el-button
        >
        <el-button
          v-if="can('audit:read')"
          native-type="button"
          :disabled="pending"
          @click="exportPage"
        >
          导出当前页
        </el-button>
      </ValidatedForm>
      <p class="fine-print">导出使用当前筛选条件和页码，每页最多 20 条；文件包含总数及分页信息。</p>
      <OperationFeedback :failure="failure" :success="success" />
      <div class="table-scroll" :aria-busy="pending">
        <el-table :data="events.items">
          <!-- @vue-generic {AuditPage['items'][number]} -->
          <el-table-column label="时间"
            ><template #default="{ row: event }">{{
              new Date(event.occurredAt).toLocaleString()
            }}</template></el-table-column
          >
          <!-- @vue-generic {AuditPage['items'][number]} -->
          <el-table-column label="动作 / 目标"
            ><template #default="{ row: event }">
              <strong>{{ event.action }}</strong
              ><small class="muted break-anywhere">{{ event.target }}</small>
            </template></el-table-column
          >
          <!-- @vue-generic {AuditPage['items'][number]} -->
          <el-table-column label="主体"
            ><template #default="{ row: event }"
              ><span class="mono break-anywhere">{{ event.actorId }}</span></template
            ></el-table-column
          >
          <!-- @vue-generic {AuditPage['items'][number]} -->
          <el-table-column label="结果"
            ><template #default="{ row: event }">
              <span class="status-pill" :class="{ disabled: event.outcome !== 'SUCCESS' }">{{
                outcomes[event.outcome]
              }}</span>
            </template></el-table-column
          >
          <!-- @vue-generic {AuditPage['items'][number]} -->
          <el-table-column label="请求关联"
            ><template #default="{ row: event }">
              <small class="mono">trace: {{ event.traceId }}</small
              ><small class="mono">request: {{ event.requestId }}</small>
            </template></el-table-column
          >
          <template #empty
            ><span v-if="!pending &amp;&amp; !failure &amp;&amp; !events.items.length"
              >暂无符合条件的审计记录</span
            ></template
          >
        </el-table>
      </div>
      <PageControls
        :page="page"
        :size="events.size"
        :total="events.total"
        :pending="pending"
        @page="changePage"
      />
    </div>
  </section>
</template>
