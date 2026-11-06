<script setup lang="ts">
// 工作台导航：桌面侧栏与移动抽屉共用已经过权限筛选的入口，只负责展示和导航事件。
import { computed, type Component } from 'vue';
import {
  Bell,
  Close,
  Connection,
  DataAnalysis,
  DocumentChecked,
  FolderOpened,
  List,
  Monitor,
  Tickets,
  Timer,
  TrendCharts,
  User
} from '@element-plus/icons-vue';

const props = defineProps<{
  sections: { id: string; label: string }[];
  activeId: string;
  showClose?: boolean;
}>();
const emit = defineEmits<{ navigate: [id: string]; close: [] }>();
const groupDefinitions = [
  { label: '资源监控', ids: ['hosts', 'agents', 'metrics', 'alerts', 'evidence'] },
  { label: '任务自动化', ids: ['tasks', 'schedules'] },
  { label: '系统管理', ids: ['groups', 'identity', 'audit'] }
];
// 先使用上层已经授权的入口，再过滤空分组；导航分组本身不会授予任何业务权限。
const navigationGroups = computed(() =>
  groupDefinitions
    .map((group) => ({
      label: group.label,
      sections: props.sections.filter((section) => group.ids.includes(section.id))
    }))
    .filter((group) => group.sections.length > 0)
);
const sectionIcons: Record<string, Component> = {
  hosts: Monitor,
  agents: Connection,
  metrics: TrendCharts,
  alerts: Bell,
  evidence: DocumentChecked,
  tasks: Tickets,
  schedules: Timer,
  groups: FolderOpened,
  identity: User,
  audit: List
};
</script>

<template>
  <div class="workspace-navigation">
    <div class="sidebar-brand-row">
      <a
        class="brand-lockup"
        :href="sections[0] ? `/${sections[0].id}` : '/'"
        @click.prevent="emit('navigate', sections[0]?.id ?? '')"
      >
        <span class="brand-icon" aria-hidden="true"><el-icon><DataAnalysis /></el-icon></span>
        <span class="brand-text"><span class="wordmark">Lis<span>Ops</span></span></span>
      </a>
      <el-button
        v-if="showClose"
        class="drawer-close"
        text
        :icon="Close"
        aria-label="关闭导航"
        @click="emit('close')"
      />
    </div>
    <nav class="workspace-nav" aria-label="工作台导航">
      <section v-for="group in navigationGroups" :key="group.label" class="navigation-group" :aria-label="group.label">
        <h2 class="navigation-group-label">{{ group.label }}</h2>
        <el-button
          v-for="section in group.sections"
          :key="section.id"
          native-type="button"
          :class="{ active: activeId === section.id }"
          :aria-current="activeId === section.id ? 'page' : undefined"
          @click="emit('navigate', section.id)"
        >
          <el-icon aria-hidden="true"><component :is="sectionIcons[section.id] ?? Monitor" /></el-icon>
          <span>{{ section.label }}</span>
        </el-button>
      </section>
    </nav>
    <div class="sidebar-bottom">
      <div class="sidebar-footer"><span>LisOps 控制台</span><span>V1</span></div>
    </div>
  </div>
</template>
