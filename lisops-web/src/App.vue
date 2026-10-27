<script setup lang="ts">
// 应用外壳入口：恢复浏览器会话，并按当前动作权限展示可访问的业务页面。
import { computed, onMounted, ref, watch } from 'vue';
import OperationFeedback from './components/OperationFeedback.vue';
import { useOperation } from './composables/operation';
import { useSession } from './composables/session';
import AuditView from './views/AuditView.vue';
import AgentsView from './views/AgentsView.vue';
import GroupsView from './views/GroupsView.vue';
import HostsView from './views/HostsView.vue';
import IdentityView from './views/IdentityView.vue';
import LoginView from './views/LoginView.vue';
import MetricsView from './views/MetricsView.vue';
import AlertsView from './views/AlertsView.vue';
import EvidenceView from './views/EvidenceView.vue';

const { session, restoring, restoreSession, logout, can } = useSession();
const { pending, failure, execute } = useOperation();
const activeTab = ref('hosts');
const sections = computed(() =>
  [
    { id: 'hosts', label: '主机资产', action: 'host:read' },
    { id: 'agents', label: '探针连接', action: 'host:read' },
    { id: 'metrics', label: '主机指标', action: 'metric:read' },
    { id: 'alerts', label: '告警与规则', action: 'alert:read' },
    { id: 'evidence', label: '只读诊断证据', action: 'evidence:read' },
    { id: 'groups', label: '主机分组', action: 'group:read' },
    { id: 'identity', label: '用户与角色', action: 'identity:manage' },
    { id: 'audit', label: '审计记录', action: 'audit:read' }
  ].filter((section) => can(section.action))
);

// 权限改变后重新选择可访问页，避免导航停留在已失去权限的区域。
watch(sections, (available) => {
  if (!available.some((section) => section.id === activeTab.value))
    activeTab.value = available[0]?.id ?? '';
});
// 登录成功已建立新会话，旧恢复失败不再代表当前状态；后续请求失败仍由各自操作展示。
watch(session, (identity) => {
  if (identity) failure.value = null;
});
onMounted(() => execute(restoreSession));
</script>

<template>
  <div v-if="restoring" class="loading-screen" role="status">正在恢复登录状态…</div>
  <template v-else-if="!session">
    <LoginView />
    <div class="login-system-feedback"><OperationFeedback :failure="failure" /></div>
  </template>
  <div v-else class="workspace">
    <aside class="sidebar">
      <a class="wordmark" href="#" @click.prevent="activeTab = sections[0]?.id ?? ''"
        >Lis<span>Ops</span></a
      >
      <p class="sidebar-caption">运维管理工作台</p>
      <nav aria-label="工作台导航">
        <button
          v-for="section in sections"
          :key="section.id"
          type="button"
          :class="{ active: activeTab === section.id }"
          :aria-current="activeTab === section.id ? 'page' : undefined"
          @click="activeTab = section.id"
        >
          {{ section.label }}
        </button>
      </nav>
      <div class="sidebar-note">资产、指标与告警<br />受控只读诊断</div>
    </aside>
    <div class="workspace-body">
      <header class="topbar">
        <span class="environment-badge">管理控制台</span>
        <div class="button-row">
          <span>{{ session.username }}</span>
          <button type="button" :disabled="pending" @click="execute(restoreSession)">
            刷新身份
          </button>
          <button type="button" :disabled="pending" @click="execute(logout)">退出登录</button>
        </div>
      </header>
      <main class="content">
        <OperationFeedback :failure="failure" />
        <HostsView v-if="activeTab === 'hosts'" />
        <AgentsView v-else-if="activeTab === 'agents'" />
        <MetricsView v-else-if="activeTab === 'metrics'" />
        <AlertsView v-else-if="activeTab === 'alerts'" />
        <EvidenceView v-else-if="activeTab === 'evidence'" />
        <GroupsView v-else-if="activeTab === 'groups'" />
        <IdentityView v-else-if="activeTab === 'identity'" />
        <AuditView v-else-if="activeTab === 'audit'" />
        <section v-else class="empty-state">
          <h1>暂未分配功能权限</h1>
          <p>请联系管理员为当前账户分配角色与主机范围。</p>
        </section>
      </main>
    </div>
  </div>
</template>
