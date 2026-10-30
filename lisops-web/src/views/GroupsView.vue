<script setup lang="ts">
// 主机分组入口：管理分组名称、删除确认以及组内资产的分页查看。
import ValidatedForm from '../components/ValidatedForm.vue';
import { onMounted, ref, shallowRef } from 'vue';
import {
  createHostGroup,
  deleteHostGroup,
  listGroupMembers,
  listHostGroups,
  updateHostGroup
} from '../api/groups';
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
  groups.value = await listHostGroups();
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
    if (group) await updateHostGroup(group.id, { name: groupName.value, version: group.version });
    else await createHostGroup({ name: groupName.value });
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
    await deleteHostGroup(group.id, group.version);
    deleteTarget.value = null;
    await loadGroups();
    success.value = '分组已删除。';
  });
}

/** 查询当前选定分组的指定成员页。 */
async function loadMembers(): Promise<void> {
  if (!memberGroup.value) return;
  members.value = await listGroupMembers(memberGroup.value.id, {
    page: memberPage.value,
    size: 10
  });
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
      <el-button
        type="primary"
        v-if="can('group:write')"
        class="primary"
        native-type="button"
        @click="editGroup(null)"
      >
        ＋ 新建分组
      </el-button>
    </header>
    <div class="card">
      <div class="panel-heading">
        <h2>全部分组</h2>
        <el-button native-type="button" :disabled="pending" @click="execute(loadGroups)"
          >刷新</el-button
        >
      </div>
      <OperationFeedback :failure="failure" :success="success" />
      <div class="table-scroll">
        <el-table :data="groups">
          <!-- @vue-generic {HostGroup} -->
          <el-table-column label="分组名称"
            ><template #default="{ row: group }">
              <strong>{{ group.name }}</strong>
            </template></el-table-column
          >
          <!-- @vue-generic {HostGroup} -->
          <el-table-column label="可见主机数"
            ><template #default="{ row: group }">{{ group.memberCount }}</template></el-table-column
          >
          <!-- @vue-generic {HostGroup} -->
          <el-table-column label="创建时间"
            ><template #default="{ row: group }">{{
              new Date(group.createdAt).toLocaleString()
            }}</template></el-table-column
          >
          <!-- @vue-generic {HostGroup} -->
          <el-table-column label="操作"
            ><template #default="{ row: group }">
              <div class="row-actions">
                <el-button
                  v-if="can('host:read')"
                  native-type="button"
                  :disabled="pending"
                  @click="openMembers(group)"
                >
                  查看成员</el-button
                ><el-button
                  v-if="can('group:write')"
                  native-type="button"
                  @click="editGroup(group)"
                >
                  编辑</el-button
                ><el-button
                  link
                  type="danger"
                  v-if="can('group:write')"
                  class="danger-link"
                  native-type="button"
                  @click="deleteTarget = group"
                >
                  删除
                </el-button>
              </div>
            </template></el-table-column
          >
          <template #empty
            ><span v-if="!pending &amp;&amp; !failure &amp;&amp; !groups.length"
              >暂无主机分组</span
            ></template
          >
        </el-table>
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
      ><ValidatedForm :model="{ groupName }" class="form-stack" @submit.prevent="saveGroup">
        <el-form-item
          label="分组名称"
          prop="groupName"
          :rules="[
            { required: true, message: '请填写分组名称', trigger: 'change' },
            { max: 128, message: '分组名称最多128个字符', trigger: 'blur' }
          ]"
          ><el-input v-model="groupName" required maxlength="128" autofocus /></el-form-item
        ><OperationFeedback :failure="failure" />
        <div class="form-actions">
          <el-button native-type="button" :disabled="pending" @click="editor = null">取消</el-button
          ><el-button type="primary" class="primary" native-type="submit" :disabled="pending"
            >保存分组</el-button
          >
        </div>
      </ValidatedForm></DialogPanel
    >
    <DialogPanel v-if="deleteTarget" title="删除分组" :busy="pending" @close="deleteTarget = null"
      ><p>确认删除「{{ deleteTarget.name }}」？只有空分组可以删除。</p>
      <OperationFeedback :failure="failure" />
      <div class="form-actions">
        <el-button native-type="button" :disabled="pending" @click="deleteTarget = null"
          >取消</el-button
        ><el-button
          type="danger"
          class="danger-button"
          native-type="button"
          :disabled="pending"
          @click="deleteGroup"
        >
          确认删除
        </el-button>
      </div></DialogPanel
    >
    <DialogPanel
      v-if="memberGroup"
      :title="`${memberGroup.name} · 可见成员`"
      :busy="pending"
      @close="memberGroup = null"
      ><OperationFeedback :failure="failure" />
      <div class="table-scroll">
        <el-table :data="members.items">
          <!-- @vue-generic {HostPage['items'][number]} -->
          <el-table-column label="主机名称"
            ><template #default="{ row: host }">{{ host.name }}</template></el-table-column
          >
          <!-- @vue-generic {HostPage['items'][number]} -->
          <el-table-column label="地址"
            ><template #default="{ row: host }"
              ><span class="mono">{{ host.address }}</span></template
            ></el-table-column
          >
          <!-- @vue-generic {HostPage['items'][number]} -->
          <el-table-column label="注册状态"
            ><template #default="{ row: host }">{{
              host.registrationStatus === 'UNREGISTERED' ? '未注册' : '已注册'
            }}</template></el-table-column
          >
          <template #empty
            ><span v-if="!pending &amp;&amp; !failure &amp;&amp; !members.items.length"
              >暂无获授权的组成员</span
            ></template
          >
        </el-table>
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
