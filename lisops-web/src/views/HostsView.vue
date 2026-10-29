<script setup lang="ts">
// 主机资产入口：管理筛选分页、资产编辑、批量分组、资源授权与注册凭证。
import ValidatedForm from '../components/ValidatedForm.vue';
import { computed, onMounted, reactive, ref, shallowRef } from 'vue';
import { listHostGroups } from '../api/groups';
import { deleteHost as removeHost, listHosts, moveHostsToGroup } from '../api/hosts';
import DialogPanel from '../components/DialogPanel.vue';
import HostEditor from '../components/HostEditor.vue';
import HostGrants from '../components/HostGrants.vue';
import OperationFeedback from '../components/OperationFeedback.vue';
import PageControls from '../components/PageControls.vue';
import RegistrationCredentials from '../components/RegistrationCredentials.vue';
import { useOperation } from '../composables/operation';
import { availablePage } from '../composables/page-range';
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
  hosts.value = await listHosts({ ...filters, page: page.value });
  const nextAvailablePage = availablePage(page.value, hosts.value.total, hosts.value.size);
  if (page.value > nextAvailablePage) {
    page.value = nextAvailablePage;
    await loadHosts();
  }
  selectedIds.value = [];
}

/** 加载主机列表，并在有权限时同步分组选项。 */
async function loadPage(): Promise<void> {
  await loadHosts();
  if (can('group:read')) groups.value = await listHostGroups();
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
    await removeHost(host.id, host.version);
    deleteTarget.value = null;
    await loadPage();
    success.value = '主机资产已删除。';
  });
}

/** 携带每台主机的版本批量调整分组；分组变更不改变主机授权。 */
function batchMove(): void {
  void execute(async () => {
    const selection = hosts.value.items.filter((host) => selectedIds.value.includes(host.id));
    await moveHostsToGroup({
      hosts: selection.map((host) => ({ id: host.id, version: host.version })),
      groupId: batchGroupId.value || null
    });
    await loadPage();
    success.value = '所选主机分组已更新。分组不会改变主机授权。';
  });
}

/** 表格选择仅属于当前页，刷新列表后由组件清除，禁止跨页批量操作。 */
function selectHosts(selection: Host[]): void {
  selectedIds.value = selection.map((host) => host.id);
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
      <el-button
        type="primary"
        v-if="can('host:write')"
        class="primary"
        native-type="button"
        @click="editor = { host: null }"
      >
        ＋ 登记主机
      </el-button>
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
      <ValidatedForm :model="filters" class="filter-row" @submit.prevent="applyFilters">
        <el-form-item
          label="主机名称"
          prop="name"
          :rules="[{ max: 128, message: '主机名称最多128个字符', trigger: 'blur' }]"
          ><el-input v-model="filters.name" placeholder="按名称筛选" maxlength="128"
        /></el-form-item>
        <el-form-item v-if="can('group:read')" label="分组" prop="groupId"
          ><el-select v-model="filters.groupId">
            <el-option value="" :label="'全部分组'" />
            <el-option
              v-for="group in groups"
              :key="group.id"
              :value="group.id"
              :label="`${group.name}`"
            /> </el-select
        ></el-form-item>
        <el-form-item label="注册状态" prop="status"
          ><el-select v-model="filters.status">
            <el-option value="" :label="'全部状态'" />
            <el-option value="UNREGISTERED" :label="'未注册'" />
            <el-option value="REGISTERED" :label="'已注册'" /> </el-select
        ></el-form-item>
        <el-form-item label="排序字段" prop="sort"
          ><el-select v-model="filters.sort">
            <el-option value="name" :label="'名称'" />
            <el-option value="identifier" :label="'唯一标识'" />
            <el-option value="address" :label="'地址'" />
            <el-option value="createdAt" :label="'创建时间'" /> </el-select
        ></el-form-item>
        <el-form-item label="顺序" prop="order"
          ><el-select v-model="filters.order">
            <el-option value="asc" :label="'升序'" />
            <el-option value="desc" :label="'降序'" /> </el-select
        ></el-form-item>
        <el-form-item label="每页" prop="size"
          ><el-select v-model.number="filters.size">
            <el-option :value="10" :label="'10 条'" />
            <el-option :value="20" :label="'20 条'" />
            <el-option :value="50" :label="'50 条'" /> </el-select
        ></el-form-item>
        <el-button native-type="submit" :disabled="pending">查询</el-button>
        <el-button native-type="button" :disabled="pending" @click="execute(loadPage)"
          >刷新</el-button
        >
      </ValidatedForm>
      <OperationFeedback :failure="failure" :success="success" />
      <div v-if="can('host:write')" class="bulk-actions">
        <span>已选择 {{ selectedIds.length }} 台</span
        ><el-select v-model="batchGroupId" aria-label="批量目标分组">
          <el-option value="" :label="'移出分组'" />
          <el-option
            v-for="group in groups"
            :key="group.id"
            :value="group.id"
            :label="`移入 ${group.name}`" /></el-select
        ><el-button
          native-type="button"
          :disabled="pending || !selectedIds.length"
          @click="batchMove"
        >
          调整分组
        </el-button>
      </div>
      <div class="table-scroll" :aria-busy="pending">
        <el-table :data="hosts.items" row-key="id" @selection-change="selectHosts">
          <el-table-column
            v-if="can('host:write')"
            type="selection"
            :selectable="() => !pending"
            :reserve-selection="false"
          />
          <!-- @vue-generic {Host} -->
          <el-table-column label="主机"
            ><template #default="{ row: host }">
              <el-button link class="text-link" native-type="button" @click="detailHost = host">
                {{ host.name }}</el-button
              ><small class="muted mono">{{ host.identifier }}</small>
            </template></el-table-column
          >
          <!-- @vue-generic {Host} -->
          <el-table-column label="地址"
            ><template #default="{ row: host }"
              ><span class="mono">{{ host.address }}</span></template
            ></el-table-column
          >
          <!-- @vue-generic {Host} -->
          <el-table-column label="平台"
            ><template #default="{ row: host }">{{
              host.platform === 'LINUX' ? 'Linux' : 'Windows'
            }}</template></el-table-column
          >
          <!-- @vue-generic {Host} -->
          <el-table-column label="分组"
            ><template #default="{ row: host }">{{
              groupLabel(host.groupId)
            }}</template></el-table-column
          >
          <!-- @vue-generic {Host} -->
          <el-table-column label="注册状态"
            ><template #default="{ row: host }">
              <span class="status-pill">{{
                host.registrationStatus === 'UNREGISTERED' ? '未注册' : '已注册'
              }}</span>
            </template></el-table-column
          >
          <!-- @vue-generic {Host} -->
          <el-table-column label="操作"
            ><template #default="{ row: host }">
              <div class="row-actions">
                <el-button v-if="can('host:write')" native-type="button" @click="editor = { host }">
                  编辑</el-button
                ><el-button v-if="can('host:grant')" native-type="button" @click="grantHost = host">
                  授权</el-button
                ><el-button
                  v-if="hasCredentialAction"
                  native-type="button"
                  @click="credentialHost = host"
                >
                  凭证</el-button
                ><el-button
                  link
                  type="danger"
                  v-if="can('host:write')"
                  class="danger-link"
                  native-type="button"
                  @click="deleteTarget = host"
                >
                  删除
                </el-button>
              </div>
            </template></el-table-column
          >
          <template #empty
            ><span v-if="!pending &amp;&amp; !failure &amp;&amp; !hosts.items.length">
              暂无符合条件的授权主机
            </span></template
          >
        </el-table>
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
        <el-button native-type="button" :disabled="pending" @click="deleteTarget = null"
          >取消</el-button
        ><el-button
          type="danger"
          class="danger-button"
          native-type="button"
          :disabled="pending"
          @click="deleteHost"
        >
          确认删除
        </el-button>
      </div></DialogPanel
    >
  </section>
</template>
