<script setup lang="ts">
// 主机分组入口：管理分组名称、删除确认以及组内资产的分页查看。
import { onMounted, ref, shallowRef } from 'vue';
import { queryString, request } from '../api/client';
import DialogPanel from '../components/DialogPanel.vue';
import OperationFeedback from '../components/OperationFeedback.vue';
import PageControls from '../components/PageControls.vue';
import { useOperation } from '../composables/operation';
import { useSession } from '../composables/session';
import type { HostGroup, HostPage } from '../generated/identity-hosts-api';

const { can } = useSession();
const { pending, failure, success, execute } = useOperation();
const groups = ref<HostGroup[]>([]);
const editor = shallowRef<{ group: HostGroup | null } | null>(null);
const groupName = ref('');
const deleteTarget = shallowRef<HostGroup | null>(null);
const memberGroup = shallowRef<HostGroup | null>(null);
const members = shallowRef<HostPage>({ items: [], total: 0, page: 1, size: 10 });
const memberPage = ref(1);

/** 读取可访问的主机分组供列表和成员查看使用。 */
async function loadGroups(): Promise<void> {
  groups.value = await request('/host-groups', 'HostGroups');
}
onMounted(() => execute(loadGroups));

/** 初始化新建或编辑分组的表单，并清除上次操作错误。 */
function editGroup(group: HostGroup | null): void {
  groupName.value = group?.name ?? '';
  failure.value = null;
  editor.value = { group };
}

/** 创建分组或携带版本更新名称，成功后关闭编辑框并刷新列表。 */
function saveGroup(): void {
  if (!editor.value) return;
  const group = editor.value.group;
  void execute(async () => {
    if (group)
      await request(`/host-groups/${group.id}`, 'HostGroup', {
        method: 'PUT',
        body: { name: groupName.value, version: group.version }
      });
    else
      await request('/host-groups', 'HostGroup', {
        method: 'POST',
        body: { name: groupName.value }
      });
    editor.value = null;
    await loadGroups();
    success.value = '分组已保存。';
  });
}

/** 对已确认的目标携带版本号删除，成功后刷新分组列表。 */
function deleteGroup(): void {
  const group = deleteTarget.value;
  if (!group) return;
  void execute(async () => {
    await request(
      `/host-groups/${group.id}` + queryString({ version: group.version }),
      'NullResult',
      { method: 'DELETE' }
    );
    deleteTarget.value = null;
    await loadGroups();
    success.value = '分组已删除。';
  });
}

/** 查询当前选定分组的指定成员页。 */
async function loadMembers(): Promise<void> {
  if (!memberGroup.value) return;
  members.value = await request(
    `/host-groups/${memberGroup.value.id}/members` +
      queryString({ page: memberPage.value, size: 10 }),
    'HostPage'
  );
}

/** 切换成员查看目标，清除旧组数据后从第一页加载。 */
function openMembers(group: HostGroup): void {
  memberGroup.value = group;
  memberPage.value = 1;
  members.value = { items: [], total: 0, page: 1, size: 10 };
  void execute(loadMembers);
}

/** 切换当前分组的成员页并重新加载。 */
function changeMemberPage(nextPage: number): void {
  memberPage.value = nextPage;
  void execute(loadMembers);
}
</script>

<template>
  <section>
    <header class="page-heading">
      <div>
        <p class="eyebrow">HOST ORGANIZATION</p>
        <h1>主机分组</h1>
        <p class="muted">单层分组用于整理资产，不会向组成员隐式授予权限。</p>
      </div>
      <button v-if="can('group:write')" class="primary" type="button" @click="editGroup(null)">
        ＋ 新建分组
      </button>
    </header>
    <div class="card">
      <div class="panel-heading">
        <h2>全部分组</h2>
        <button type="button" :disabled="pending" @click="execute(loadGroups)">刷新</button>
      </div>
      <OperationFeedback :failure="failure" :success="success" />
      <div class="table-scroll">
        <table>
          <thead>
            <tr>
              <th>分组名称</th>
              <th>可见主机数</th>
              <th>创建时间</th>
              <th>操作</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="group in groups" :key="group.id">
              <td>
                <strong>{{ group.name }}</strong>
              </td>
              <td>{{ group.memberCount }}</td>
              <td>{{ new Date(group.createdAt).toLocaleString() }}</td>
              <td>
                <div class="row-actions">
                  <button
                    v-if="can('host:read')"
                    type="button"
                    :disabled="pending"
                    @click="openMembers(group)"
                  >
                    查看成员</button
                  ><button v-if="can('group:write')" type="button" @click="editGroup(group)">
                    编辑</button
                  ><button
                    v-if="can('group:write')"
                    class="danger-link"
                    type="button"
                    @click="deleteTarget = group"
                  >
                    删除
                  </button>
                </div>
              </td>
            </tr>
            <tr v-if="!pending && !failure && !groups.length">
              <td colspan="4" class="empty-cell">暂无主机分组</td>
            </tr>
          </tbody>
        </table>
      </div>
      <p class="fine-print">
        在主机资产页编辑主机或批量调整分组。删除非空分组会被拒绝，请先显式迁移成员。
      </p>
    </div>
    <DialogPanel
      v-if="editor"
      :title="editor.group ? '编辑分组' : '新建分组'"
      :busy="pending"
      @close="editor = null"
      ><form class="form-stack" @submit.prevent="saveGroup">
        <label>分组名称<input v-model="groupName" required maxlength="128" autofocus /></label
        ><OperationFeedback :failure="failure" />
        <div class="form-actions">
          <button type="button" :disabled="pending" @click="editor = null">取消</button
          ><button class="primary" type="submit" :disabled="pending">保存分组</button>
        </div>
      </form></DialogPanel
    >
    <DialogPanel v-if="deleteTarget" title="删除分组" :busy="pending" @close="deleteTarget = null"
      ><p>确认删除「{{ deleteTarget.name }}」？只有空分组可以删除。</p>
      <OperationFeedback :failure="failure" />
      <div class="form-actions">
        <button type="button" :disabled="pending" @click="deleteTarget = null">取消</button
        ><button class="danger-button" type="button" :disabled="pending" @click="deleteGroup">
          确认删除
        </button>
      </div></DialogPanel
    >
    <DialogPanel
      v-if="memberGroup"
      :title="`${memberGroup.name} · 可见成员`"
      :busy="pending"
      @close="memberGroup = null"
      ><OperationFeedback :failure="failure" />
      <div class="table-scroll">
        <table>
          <thead>
            <tr>
              <th>主机名称</th>
              <th>地址</th>
              <th>注册状态</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="host in members.items" :key="host.id">
              <td>{{ host.name }}</td>
              <td class="mono">{{ host.address }}</td>
              <td>{{ host.registrationStatus === 'UNREGISTERED' ? '未注册' : '已注册' }}</td>
            </tr>
            <tr v-if="!pending && !failure && !members.items.length">
              <td colspan="3" class="empty-cell">暂无获授权的组成员</td>
            </tr>
          </tbody>
        </table>
      </div>
      <PageControls
        :page="memberPage"
        :size="members.size"
        :total="members.total"
        :pending="pending"
        @page="changeMemberPage"
    /></DialogPanel>
  </section>
</template>
