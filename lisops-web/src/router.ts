// 应用路由：URL 与导航共用动作权限元数据，身份恢复完成前不挂载业务页。
import { createRouter, createWebHistory, type RouterHistory } from 'vue-router';
import { h } from 'vue';
import HostsView from './views/HostsView.vue';
import AgentsView from './views/AgentsView.vue';
import MetricsView from './views/MetricsView.vue';
import AlertsView from './views/AlertsView.vue';
import EvidenceView from './views/EvidenceView.vue';
import GroupsView from './views/GroupsView.vue';
import IdentityView from './views/IdentityView.vue';
import AuditView from './views/AuditView.vue';
import TasksView from './views/tasks/TasksView.vue';
import SchedulePlans from './views/schedules/SchedulePlans.vue';
import { useSession } from './composables/session';

export const sections = [
  { id: 'hosts', label: '主机资产', action: 'host:read', component: HostsView },
  { id: 'agents', label: '探针连接', action: 'host:read', component: AgentsView },
  { id: 'metrics', label: '主机指标', action: 'metric:read', component: MetricsView },
  { id: 'alerts', label: '告警与规则', action: 'alert:read', component: AlertsView },
  { id: 'evidence', label: '只读诊断证据', action: 'evidence:read', component: EvidenceView },
  { id: 'tasks', label: '受控任务', action: 'task:read', component: TasksView },
  { id: 'schedules', label: '定时巡检', action: 'task:read', component: SchedulePlans },
  { id: 'groups', label: '主机分组', action: 'group:read', component: GroupsView },
  { id: 'identity', label: '用户与角色', action: 'identity:manage', component: IdentityView },
  { id: 'audit', label: '审计记录', action: 'audit:read', component: AuditView }
];

/** 生产使用浏览器历史；独立测试注入 Vue Router 自带内存历史。 */
export function createApplicationRouter(history: RouterHistory = createWebHistory()) {
  const router = createRouter({
    history,
    routes: [
      ...sections.map(({ id, action, component }) => ({
        path: `/${id}`,
        name: id,
        component,
        meta: { action }
      })),
      {
        path: '/:pathMatch(.*)*',
        name: 'empty',
        component: {
          render: () =>
            h('section', { class: 'empty-state' }, [
              h('h1', '暂未分配功能权限'),
              h('p', '请联系管理员为当前账户分配角色与主机范围。')
            ])
        }
      }
    ]
  });
  router.beforeEach((target) => {
    const { session, restoring, can } = useSession();
    if (restoring.value || !session.value) return true;
    const first = sections.find((section) => can(section.action));
    if (target.meta.action && can(String(target.meta.action))) return true;
    return target.name === 'empty' && !first
      ? true
      : { path: first ? `/${first.id}` : '/', replace: true };
  });
  return router;
}
