<script setup lang="ts">
// 审计查询入口：按关联信息筛选事件、分页查看并导出当前页。
import { onMounted, reactive, ref, shallowRef } from 'vue';
import { queryString, request } from '../api/client';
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
  events.value = await request(
    '/audit-events' + queryString({ ...filters, page: page.value, size: 20 }),
    'AuditPage'
  );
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
      <form class="filter-row" @submit.prevent="applyFilters">
        <label
          >动作<input
            v-model="filters.action"
            placeholder="动作名称"
            maxlength="64"
            pattern="[a-zA-Z0-9:_.-]{1,64}" /></label
        ><label
          >结果<select v-model="filters.outcome">
            <option value="">全部结果</option>
            <option value="SUCCESS">成功</option>
            <option value="DENIED">拒绝</option>
            <option value="FAILURE">失败</option>
          </select></label
        ><label
          >链路编号<input
            v-model="filters.traceId"
            placeholder="traceId"
            maxlength="32"
            pattern="[0-9a-f]{32}" /></label
        ><label
          >操作者编号<input
            v-model="filters.actorId"
            placeholder="UUID"
            pattern="[0-9a-fA-F-]{36}" /></label
        ><button type="submit" :disabled="pending">查询</button
        ><button type="button" :disabled="pending" @click="execute(loadEvents)">刷新</button>
        <button v-if="can('audit:read')" type="button" :disabled="pending" @click="exportPage">
          导出当前页
        </button>
      </form>
      <p class="fine-print">导出使用当前筛选条件和页码，每页最多 20 条；文件包含总数及分页信息。</p>
      <OperationFeedback :failure="failure" :success="success" />
      <div class="table-scroll" :aria-busy="pending">
        <table>
          <thead>
            <tr>
              <th>时间</th>
              <th>动作 / 目标</th>
              <th>主体</th>
              <th>结果</th>
              <th>请求关联</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="event in events.items" :key="event.id">
              <td>{{ new Date(event.occurredAt).toLocaleString() }}</td>
              <td>
                <strong>{{ event.action }}</strong
                ><small class="muted break-anywhere">{{ event.target }}</small>
              </td>
              <td class="mono break-anywhere">{{ event.actorId }}</td>
              <td>
                <span class="status-pill" :class="{ disabled: event.outcome !== 'SUCCESS' }">{{
                  outcomes[event.outcome]
                }}</span>
              </td>
              <td>
                <small class="mono">trace: {{ event.traceId }}</small
                ><small class="mono">request: {{ event.requestId }}</small>
              </td>
            </tr>
            <tr v-if="!pending && !failure && !events.items.length">
              <td colspan="5" class="empty-cell">暂无符合条件的审计记录</td>
            </tr>
          </tbody>
        </table>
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
