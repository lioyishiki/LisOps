<script setup lang="ts">
// 应用外壳入口：恢复浏览器会话，并按当前动作权限展示可访问的业务页面。
import { computed, onMounted, watch } from 'vue';
import LoginView from './views/LoginView.vue';
import OperationFeedback from './components/OperationFeedback.vue';
import { useOperation } from './composables/operation';
import { useSession } from './composables/session';
import { RouterView, useRoute, useRouter } from 'vue-router';
import { sections as navigation } from './router';

const { session, restoring, restoreSession, logout, can } = useSession();
const { pending, failure, execute } = useOperation();
const route = useRoute();
const router = useRouter();
const sections = computed(() => navigation.filter((section) => can(section.action)));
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
    <aside class="sidebar">
      <a
        class="wordmark"
        href="/"
        @click.prevent="router.push(sections[0] ? `/${sections[0].id}` : '/')"
        >Lis<span>Ops</span></a
      >
      <p class="sidebar-caption">运维管理工作台</p>
      <nav aria-label="工作台导航">
        <el-button
          v-for="section in sections"
          :key="section.id"
          native-type="button"
          :class="{ active: route.name === section.id }"
          :aria-current="route.name === section.id ? 'page' : undefined"
          @click="router.push(`/${section.id}`)"
        >
          {{ section.label }}
        </el-button>
      </nav>
      <div class="sidebar-note">资产、指标与告警<br />受控任务与定时巡检</div>
    </aside>
    <div class="workspace-body">
      <header class="topbar">
        <span class="environment-badge">管理控制台</span>
        <div class="button-row">
          <span>{{ session.username }}</span>
          <el-button native-type="button" :disabled="pending" @click="execute(restoreSession)">
            刷新身份
          </el-button>
          <el-button native-type="button" :disabled="pending" @click="execute(logout)"
            >退出登录</el-button
          >
        </div>
      </header>
      <main class="content">
        <OperationFeedback :failure="failure" />
        <RouterView :key="String(route.name)" />
      </main>
    </div>
  </div>
</template>
