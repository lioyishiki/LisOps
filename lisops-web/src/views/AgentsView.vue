<script setup lang="ts">
// 探针列表入口：查询授权范围内的连接状态、有效能力和接收时间，并打开探针详情。
import { reactive, ref, shallowRef } from 'vue';
import { agentStatusLabels, disconnectLabel, receiveTime } from '../api/agent-display';
import { queryString, request } from '../api/client';
import AgentDetail from '../components/AgentDetail.vue';
import OperationFeedback from '../components/OperationFeedback.vue';
import PageControls from '../components/PageControls.vue';
import { useLiveRefresh } from '../composables/live-refresh';
import type { AgentPage } from '../generated/identity-hosts-api';

const agents = shallowRef<AgentPage>({ items: [], total: 0, page: 1, size: 20 });
const page = ref(1);
const filters = reactive({ status: '', sort: 'name', order: 'asc', size: 20 });
const detailId = ref<string | null>(null);
const { pending, failure, stale, updatedAt, refresh } = useLiveRefresh(loadAgents);

/** 查询探针分页；总数收缩导致页码越界时回到最后一个合法页。 */
async function loadAgents(): Promise<void> {
  const nextPage = await request('/agents' + queryString({ ...filters, page: page.value }), 'AgentPage');
  agents.value = nextPage;
  const lastPage = Math.max(1, Math.ceil(nextPage.total / nextPage.size));
  if (page.value > lastPage) {
    page.value = lastPage;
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
        <p class="muted">查看授权主机的在线状态、平台和基础采集能力。每 10 秒刷新。</p>
      </div>
      <button type="button" :disabled="pending" @click="refresh">刷新状态</button>
    </header>
    <p v-if="stale" class="stale-notice" role="status">
      数据已陈旧：当前连接或接口不可用，请恢复连接后刷新。
    </p>
    <p v-else class="fine-print">最近刷新：{{ updatedAt?.toLocaleTimeString() }} · 心跳时间由平台接收时记录</p>
    <div class="card">
      <form class="filter-row" @submit.prevent="applyFilters">
        <label>连接状态<select v-model="filters.status">
          <option value="">全部状态</option>
          <option value="ONLINE">在线</option><option value="OFFLINE">离线</option><option value="REVOKED">已吊销</option>
        </select></label>
        <label>排序字段<select v-model="filters.sort">
          <option value="name">名称</option><option value="lastValidHeartbeatAt">最后有效心跳</option><option value="createdAt">注册时间</option>
        </select></label>
        <label>顺序<select v-model="filters.order"><option value="asc">升序</option><option value="desc">降序</option></select></label>
        <label>每页<select v-model.number="filters.size"><option :value="10">10 条</option><option :value="20">20 条</option><option :value="50">50 条</option><option :value="100">100 条</option></select></label>
        <button type="submit" :disabled="pending">查询</button>
      </form>
      <OperationFeedback :failure="failure" />
      <div class="table-scroll" :aria-busy="pending">
        <table>
          <thead><tr><th>探针 / 主机</th><th>平台</th><th>连接状态</th><th>最后有效心跳</th><th>已启用能力</th><th>断线原因</th></tr></thead>
          <tbody>
            <tr v-for="agent in agents.items" :key="agent.id">
              <td><button type="button" class="text-link" @click="detailId = agent.id">{{ agent.name }}</button><small class="mono muted">{{ agent.hostId }}</small></td>
              <td>{{ agent.platform === 'linux-amd64' ? 'Linux amd64' : 'Windows amd64' }}</td>
              <td><span class="status-pill" :class="{ disabled: stale || agent.status !== 'ONLINE' }">{{ stale ? '待确认' : agentStatusLabels[agent.status] }}</span></td>
              <td>{{ receiveTime(agent.lastValidHeartbeatAt) }}</td>
              <td>{{ agent.capabilities.includes('BASIC_INFO') ? '基础信息' : '—' }}{{ agent.capabilities.includes('HEARTBEAT') ? ' · 心跳' : '' }}</td>
              <td>{{ disconnectLabel(agent.disconnectReason) }}</td>
            </tr>
            <tr v-if="!pending && !failure && !agents.items.length"><td colspan="6" class="empty-cell">当前授权范围内暂无探针，请先在主机资产中签发注册凭证并启动探针。</td></tr>
          </tbody>
        </table>
      </div>
      <PageControls :page="page" :size="agents.size" :total="agents.total" :pending="pending" @page="changePage" />
    </div>
    <AgentDetail v-if="detailId" :key="detailId" :agent-id="detailId" @close="detailId = null; refresh()" />
  </section>
</template>
