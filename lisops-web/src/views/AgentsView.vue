<script setup lang="ts">
// 探针列表入口：查询授权范围内的连接状态、有效能力和接收时间，并打开探针详情。
import ValidatedForm from '../components/ValidatedForm.vue';
import { reactive, ref, shallowRef } from 'vue';
import { agentStatusLabels, disconnectLabel, receiveTime } from '../api/agent-display';
import { listAgents } from '../api/agents';
import AgentDetail from '../components/AgentDetail.vue';
import OperationFeedback from '../components/OperationFeedback.vue';
import PageControls from '../components/PageControls.vue';
import { useLiveRefresh } from '../composables/live-refresh';
import { availablePage } from '../composables/page-range';
import type { AgentPage } from '../generated/identity-hosts-api';

const agents = shallowRef<AgentPage>({ items: [], total: 0, page: 1, size: 20 });
const page = ref(1);
const filters = reactive({ status: '', sort: 'name', order: 'asc', size: 20 });
const detailId = ref<string | null>(null);
const { pending, failure, stale, updatedAt, refresh } = useLiveRefresh(loadAgents);

/** 查询探针分页；总数收缩导致页码越界时回到最后一个合法页。 */
async function loadAgents(): Promise<void> {
  const nextPage = await listAgents({ ...filters, page: page.value });
  agents.value = nextPage;
  const nextAvailablePage = availablePage(page.value, nextPage.total, nextPage.size);
  if (page.value > nextAvailablePage) {
    page.value = nextAvailablePage;
    await loadAgents();
  }
}

/** 应用当前筛选条件，并从第一页重新读取列表。 */
function applyFilters(): void {
  page.value = 1;
  refresh();
}

/** 切换列表页码，并按照当前筛选条件重新查询。 */
function changePage(nextPage: number): void {
  page.value = nextPage;
  refresh();
}
</script>

<template>
  <section>
    <header class="page-heading">
      <div>
        <p class="eyebrow">AGENT CONNECTIONS</p>
        <h1>探针连接</h1>
        <p class="muted">查看授权主机的在线状态、平台和有效采集能力。每 10 秒刷新。</p>
      </div>
      <el-button native-type="button" :disabled="pending" @click="refresh">刷新状态</el-button>
    </header>
    <p v-if="stale" class="stale-notice" role="status">
      数据已陈旧：当前连接或接口不可用，请恢复连接后刷新。
    </p>
    <p v-else class="fine-print">
      最近刷新：{{ updatedAt?.toLocaleTimeString() }} · 心跳时间由平台接收时记录
    </p>
    <div class="card">
      <ValidatedForm :model="filters" class="filter-row" @submit.prevent="applyFilters">
        <el-form-item label="连接状态" prop="status"
          ><el-select v-model="filters.status">
            <el-option value="" :label="'全部状态'" />
            <el-option value="ONLINE" :label="'在线'" /><el-option
              value="OFFLINE"
              :label="'离线'"
            /><el-option value="REVOKED" :label="'已吊销'" /> </el-select
        ></el-form-item>
        <el-form-item label="排序字段" prop="sort"
          ><el-select v-model="filters.sort">
            <el-option value="name" :label="'名称'" /><el-option
              value="lastValidHeartbeatAt"
              :label="'最后有效心跳'"
            /><el-option value="createdAt" :label="'注册时间'" /> </el-select
        ></el-form-item>
        <el-form-item label="顺序" prop="order"
          ><el-select v-model="filters.order"
            ><el-option value="asc" :label="'升序'" /><el-option
              value="desc"
              :label="'降序'" /></el-select
        ></el-form-item>
        <el-form-item label="每页" prop="size"
          ><el-select v-model.number="filters.size"
            ><el-option :value="10" :label="'10 条'" /><el-option
              :value="20"
              :label="'20 条'" /><el-option :value="50" :label="'50 条'" /><el-option
              :value="100"
              :label="'100 条'" /></el-select
        ></el-form-item>
        <el-button native-type="submit" :disabled="pending">查询</el-button>
      </ValidatedForm>
      <OperationFeedback :failure="failure" />
      <div class="table-scroll" :aria-busy="pending">
        <el-table :data="agents.items">
          <!-- @vue-generic {AgentPage['items'][number]} -->
          <el-table-column label="探针 / 主机"
            ><template #default="{ row: agent }"
              ><el-button
                link
                native-type="button"
                class="text-link"
                @click="detailId = agent.id"
                >{{ agent.name }}</el-button
              ><small class="mono muted">{{ agent.hostId }}</small></template
            ></el-table-column
          >
          <!-- @vue-generic {AgentPage['items'][number]} -->
          <el-table-column label="平台"
            ><template #default="{ row: agent }">{{
              agent.platform === 'linux-amd64' ? 'Linux amd64' : 'Windows amd64'
            }}</template></el-table-column
          >
          <!-- @vue-generic {AgentPage['items'][number]} -->
          <el-table-column label="连接状态"
            ><template #default="{ row: agent }"
              ><span
                class="status-pill"
                :class="{ disabled: stale || agent.status !== 'ONLINE' }"
                >{{ stale ? '待确认' : agentStatusLabels[agent.status] }}</span
              ></template
            ></el-table-column
          >
          <!-- @vue-generic {AgentPage['items'][number]} -->
          <el-table-column label="最后有效心跳"
            ><template #default="{ row: agent }">{{
              receiveTime(agent.lastValidHeartbeatAt)
            }}</template></el-table-column
          >
          <!-- @vue-generic {AgentPage['items'][number]} -->
          <el-table-column label="已启用能力"
            ><template #default="{ row: agent }">{{
              agent.capabilities.join(' · ') || '—'
            }}</template></el-table-column
          >
          <!-- @vue-generic {AgentPage['items'][number]} -->
          <el-table-column label="断线原因"
            ><template #default="{ row: agent }">{{
              disconnectLabel(agent.disconnectReason)
            }}</template></el-table-column
          >
          <template #empty
            ><span v-if="!pending &amp;&amp; !failure &amp;&amp; !agents.items.length"
              >当前授权范围内暂无探针，请先在主机资产中签发注册凭证并启动探针。</span
            ></template
          >
        </el-table>
      </div>
      <PageControls
        :page="page"
        :size="agents.size"
        :total="agents.total"
        :pending="pending"
        @page="changePage"
      />
    </div>
    <AgentDetail
      v-if="detailId"
      :key="detailId"
      :agent-id="detailId"
      @close="
        detailId = null;
        refresh();
      "
    />
  </section>
</template>
