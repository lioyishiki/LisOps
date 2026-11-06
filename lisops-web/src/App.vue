<script setup lang="ts">
// 应用外壳入口：恢复浏览器会话，并按当前动作权限展示可访问的业务页面。
import { computed, onMounted, ref, watch } from 'vue';
import { useNow } from '@vueuse/core';
import { Clock, Menu, Refresh, SwitchButton } from '@element-plus/icons-vue';
import LoginView from './views/LoginView.vue';
import OperationFeedback from './components/OperationFeedback.vue';
import WorkspaceNavigation from './components/WorkspaceNavigation.vue';
import { useOperation } from './composables/operation';
import { useSession } from './composables/session';
import { RouterView, useRoute, useRouter } from 'vue-router';
import { sections as navigation } from './router';

const { session, restoring, restoreSession, logout, can } = useSession();
const { pending, failure, execute } = useOperation();
const route = useRoute();
const router = useRouter();
const sections = computed(() => navigation.filter((section) => can(section.action)));
const mobileNavigationOpen = ref(false);
const currentSection = computed(() => sections.value.find((section) => section.id === route.name));
const avatarText = computed(() => Array.from(session.value?.username ?? '').slice(0, 2).join(''));
const now = useNow({ interval: 60_000 });
const currentDate = computed(() =>
  new Intl.DateTimeFormat('zh-CN', { month: 'long', day: 'numeric', weekday: 'long' }).format(now.value)
);

/** 统一处理桌面与移动导航；选中入口后关闭移动抽屉，并保留原路由授权边界。 */
function navigate(id: string): void {
  mobileNavigationOpen.value = false;
  void router.push(id ? `/${id}` : '/');
}
// 身份恢复、登录和权限变更后重新核对直达地址，导航与最终服务端授权保持一致。
watch(
  [session, sections],
  ([identity, available]) => {
    if (!identity) return;
    if (!available.some((section) => section.id === route.name))
      void router.replace(available[0] ? `/${available[0].id}` : '/');
  },
  { immediate: true }
);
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
    <a class="skip-link" href="#main-content">跳到主要内容</a>
    <aside class="sidebar">
      <WorkspaceNavigation :sections="sections" :active-id="String(route.name)" @navigate="navigate" />
    </aside>
    <el-drawer
      v-model="mobileNavigationOpen"
      class="navigation-drawer"
      direction="ltr"
      title="工作台导航"
      :with-header="false"
      destroy-on-close
      size="min(300px, calc(100% - 32px))"
    >
      <WorkspaceNavigation
        :sections="sections"
        :active-id="String(route.name)"
        show-close
        @navigate="navigate"
        @close="mobileNavigationOpen = false"
      />
    </el-drawer>
    <div class="workspace-body">
      <header class="topbar">
        <div class="topbar-location">
          <el-button
            class="mobile-navigation-toggle"
            text
            :icon="Menu"
            aria-label="打开导航"
            :aria-expanded="mobileNavigationOpen"
            @click="mobileNavigationOpen = true"
          />
          <nav class="breadcrumb" aria-label="当前位置">
            <span>运维控制台</span><span class="breadcrumb-divider" aria-hidden="true">/</span>
            <span aria-current="page">{{ currentSection?.label ?? '管理控制台' }}</span>
          </nav>
        </div>
        <div class="topbar-actions">
          <time class="topbar-date" :datetime="now.toISOString()">
            <el-icon aria-hidden="true"><Clock /></el-icon>{{ currentDate }}
          </time>
          <div class="user-identity">
            <span class="user-avatar" aria-hidden="true">{{ avatarText }}</span>
            <div class="user-copy"><strong :title="session.username">{{ session.username }}</strong></div>
          </div>
          <el-button class="identity-refresh" text native-type="button" :icon="Refresh" :disabled="pending" @click="execute(restoreSession)">
            刷新身份
          </el-button>
          <el-button class="logout-button" text native-type="button" :icon="SwitchButton" :disabled="pending" @click="execute(logout)">退出登录</el-button>
        </div>
      </header>
      <main id="main-content" class="content" tabindex="-1">
        <OperationFeedback :failure="failure" />
        <RouterView :key="String(route.name)" />
      </main>
    </div>
  </div>
</template>
