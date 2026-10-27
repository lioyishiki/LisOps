<script setup lang="ts">
// 主机资产入口：管理筛选分页、资产编辑、批量分组、资源授权与注册凭证。
import { computed, onMounted, reactive, ref, shallowRef } from 'vue';
import { queryString, request } from '../api/client';
import DialogPanel from '../components/DialogPanel.vue';
import HostEditor from '../components/HostEditor.vue';
import HostGrants from '../components/HostGrants.vue';
import OperationFeedback from '../components/OperationFeedback.vue';
import PageControls from '../components/PageControls.vue';
import RegistrationCredentials from '../components/RegistrationCredentials.vue';
import { useOperation } from '../composables/operation';
import { useSession } from '../composables/session';
import type { Host, HostGroup, HostPage } from '../generated/identity-hosts-api';

const { can } = useSession();
const { pending, failure, success, execute } = useOperation();
const hosts = shallowRef<HostPage>({ items: [], total: 0, page: 1, size: 20 });
const groups = ref<HostGroup[]>([]);
const filters = reactive({
  name: '',
  groupId: '',
  status: '',
  sort: 'name',
  order: 'asc',
  size: 20
});
const page = ref(1);
const selectedIds = ref<string[]>([]);
const batchGroupId = ref('');
const editor = shallowRef<{ host: Host | null } | null>(null);
const grantHost = shallowRef<Host | null>(null);
const credentialHost = shallowRef<Host | null>(null);
const detailHost = shallowRef<Host | null>(null);
const deleteTarget = shallowRef<Host | null>(null);
const hasCredentialAction = computed(() =>
  ['credential:issue', 'credential:read', 'credential:revoke'].some(can)
);

/** 查询当前资产页，修正越界页码，并清除不再适用的批量选择。 */
async function loadHosts(): Promise<void> {
  hosts.value = await request('/hosts' + queryString({ ...filters, page: page.value }), 'HostPage');
  const lastPage = Math.max(1, Math.ceil(hosts.value.total / hosts.value.size));
  if (page.value > lastPage) {
    page.value = lastPage;
    await loadHosts();
  }
  selectedIds.value = [];
}

/** 加载主机列表，并在有权限时同步分组选项。 */
async function loadPage(): Promise<void> {
  await loadHosts();
  if (can('group:read')) groups.value = await request('/host-groups', 'HostGroups');
}

onMounted(() => execute(loadPage));

/** 应用当前筛选条件，并从第一页重新读取列表。 */
function applyFilters(): void {
  page.value = 1;
  void execute(loadHosts);
}

/** 切换列表页码，并按照当前筛选条件重新查询。 */
function changePage(nextPage: number): void {
  page.value = nextPage;
  void execute(loadHosts);
}

/** 关闭主机编辑框并刷新资产与分组选项。 */
function savedHost(): void {
  editor.value = null;
  void execute(async () => {
    await loadPage();
    success.value = '主机资产已保存。';
  });
}

/** 按已确认目标与版本删除资产，避免覆盖并发变更。 */
function deleteHost(): void {
  const host = deleteTarget.value;
  if (!host) return;
  void execute(async () => {
    await request(`/hosts/${host.id}` + queryString({ version: host.version }), 'NullResult', {
      method: 'DELETE'
    });
    deleteTarget.value = null;
    await loadPage();
    success.value = '主机资产已删除。';
  });
}

/** 携带每台主机的版本批量调整分组；分组变更不改变主机授权。 */
function batchMove(): void {
  void execute(async () => {
    const selection = hosts.value.items.filter((host) => selectedIds.value.includes(host.id));
    await request('/hosts/batch-group', 'NullResult', {
      method: 'POST',
      body: {
        hosts: selection.map((host) => ({ id: host.id, version: host.version })),
        groupId: batchGroupId.value || null
      }
    });
    await loadPage();
    success.value = '所选主机分组已更新。分组不会改变主机授权。';
  });
}

/** 将分组 ID 转成可见名称，未分组与无法解析的 ID 分别展示。 */
function groupLabel(groupId: string | null): string {
  return groupId ? (groups.value.find((group) => group.id === groupId)?.name ?? groupId) : '未分组';
}
</script>

<template>
  <section>
    <header class="page-heading">
      <div>
        <p class="eyebrow">ASSET INVENTORY</p>
        <h1>主机资产</h1>
        <p class="muted">当前账户获授权的主机。资产登记与探针连接状态分别管理。</p>
      </div>
      <button
        v-if="can('host:write')"
        class="primary"
        type="button"
        @click="editor = { host: null }"
      >
        ＋ 登记主机
      </button>
    </header>
    <div class="summary-row">
      <div class="summary-card">
        <span>授权范围内资产</span><strong>{{ hosts.total }}</strong>
      </div>
      <div class="summary-card">
        <span>当前能力</span><strong class="summary-text">资产与权限管理</strong>
      </div>
    </div>
    <div class="card">
      <form class="filter-row" @submit.prevent="applyFilters">
        <label
          >主机名称<input v-model="filters.name" placeholder="按名称筛选" maxlength="128"
        /></label>
        <label v-if="can('group:read')"
          >分组<select v-model="filters.groupId">
            <option value="">全部分组</option>
            <option v-for="group in groups" :key="group.id" :value="group.id">
              {{ group.name }}
            </option>
          </select></label
        >
        <label
          >注册状态<select v-model="filters.status">
            <option value="">全部状态</option>
            <option value="UNREGISTERED">未注册</option>
            <option value="REGISTERED">已注册</option>
          </select></label
        >
        <label
          >排序字段<select v-model="filters.sort">
            <option value="name">名称</option>
            <option value="identifier">唯一标识</option>
            <option value="address">地址</option>
            <option value="createdAt">创建时间</option>
          </select></label
        >
        <label
          >顺序<select v-model="filters.order">
            <option value="asc">升序</option>
            <option value="desc">降序</option>
          </select></label
        >
        <label
          >每页<select v-model.number="filters.size">
            <option :value="10">10 条</option>
            <option :value="20">20 条</option>
            <option :value="50">50 条</option>
          </select></label
        >
        <button type="submit" :disabled="pending">查询</button>
        <button type="button" :disabled="pending" @click="execute(loadPage)">刷新</button>
      </form>
      <OperationFeedback :failure="failure" :success="success" />
      <div v-if="can('host:write')" class="bulk-actions">
        <span>已选择 {{ selectedIds.length }} 台</span
        ><select v-model="batchGroupId" aria-label="批量目标分组">
          <option value="">移出分组</option>
          <option v-for="group in groups" :key="group.id" :value="group.id">
            移入 {{ group.name }}
          </option></select
        ><button type="button" :disabled="pending || !selectedIds.length" @click="batchMove">
          调整分组
        </button>
      </div>
      <div class="table-scroll" :aria-busy="pending">
        <table>
          <thead>
            <tr>
              <th v-if="can('host:write')">选择</th>
              <th>主机</th>
              <th>地址</th>
              <th>平台</th>
              <th>分组</th>
              <th>注册状态</th>
              <th>操作</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="host in hosts.items" :key="host.id">
              <td v-if="can('host:write')">
                <input
                  v-model="selectedIds"
                  type="checkbox"
                  :value="host.id"
                  :aria-label="`选择 ${host.name}`"
                  :disabled="pending"
                />
              </td>
              <td>
                <button class="text-link" type="button" @click="detailHost = host">
                  {{ host.name }}</button
                ><small class="muted mono">{{ host.identifier }}</small>
              </td>
              <td class="mono">{{ host.address }}</td>
              <td>{{ host.platform === 'LINUX' ? 'Linux' : 'Windows' }}</td>
              <td>{{ groupLabel(host.groupId) }}</td>
              <td>
                <span class="status-pill">{{
                  host.registrationStatus === 'UNREGISTERED' ? '未注册' : '已注册'
                }}</span>
              </td>
              <td>
                <div class="row-actions">
                  <button v-if="can('host:write')" type="button" @click="editor = { host }">
                    编辑</button
                  ><button v-if="can('host:grant')" type="button" @click="grantHost = host">
                    授权</button
                  ><button v-if="hasCredentialAction" type="button" @click="credentialHost = host">
                    凭证</button
                  ><button
                    v-if="can('host:write')"
                    class="danger-link"
                    type="button"
                    @click="deleteTarget = host"
                  >
                    删除
                  </button>
                </div>
              </td>
            </tr>
            <tr v-if="!pending && !failure && !hosts.items.length">
              <td :colspan="can('host:write') ? 7 : 6" class="empty-cell">
                暂无符合条件的授权主机
              </td>
            </tr>
          </tbody>
        </table>
      </div>
      <PageControls
        :page="page"
        :size="hosts.size"
        :total="hosts.total"
        :pending="pending"
        @page="changePage"
      />
    </div>
    <HostEditor
      v-if="editor"
      :host="editor.host"
      :groups="groups"
      @close="editor = null"
      @saved="savedHost"
    />
    <HostGrants v-if="grantHost" :host="grantHost" @close="grantHost = null" />
    <RegistrationCredentials
      v-if="credentialHost"
      :host="credentialHost"
      @close="credentialHost = null"
    />
    <DialogPanel v-if="detailHost" :title="detailHost.name" @close="detailHost = null"
      ><dl class="detail-grid">
        <dt>主机编号</dt>
        <dd class="mono">{{ detailHost.id }}</dd>
        <dt>唯一标识</dt>
        <dd>{{ detailHost.identifier }}</dd>
        <dt>地址</dt>
        <dd>{{ detailHost.address }}</dd>
        <dt>说明</dt>
        <dd>{{ detailHost.description || '无' }}</dd>
        <dt>版本</dt>
        <dd>{{ detailHost.version }}</dd>
        <dt>创建时间</dt>
        <dd>{{ new Date(detailHost.createdAt).toLocaleString() }}</dd>
        <dt>更新时间</dt>
        <dd>{{ new Date(detailHost.updatedAt).toLocaleString() }}</dd>
      </dl></DialogPanel
    >
    <DialogPanel
      v-if="deleteTarget"
      title="删除主机资产"
      :busy="pending"
      @close="deleteTarget = null"
      ><p>将删除「{{ deleteTarget.name }}」的资产记录，请核对主机信息。</p>
      <OperationFeedback :failure="failure" />
      <div class="form-actions">
        <button type="button" :disabled="pending" @click="deleteTarget = null">取消</button
        ><button class="danger-button" type="button" :disabled="pending" @click="deleteHost">
          确认删除
        </button>
      </div></DialogPanel
    >
  </section>
</template>
