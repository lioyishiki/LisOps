<script setup lang="ts">
// 一次性注册凭证入口：管理凭证元数据，并限制新签发原文的展示生命周期。
import { onBeforeUnmount, onMounted, ref, shallowRef, watch } from 'vue';
import { issueHostCredential, listHostCredentials, revokeHostCredential } from '../api/credentials';
import { useOperation } from '../composables/operation';
import { useSession } from '../composables/session';
import type {
  CredentialMetadata,
  CredentialPage,
  Host,
  IssuedCredential
} from '../generated/identity-hosts-api';
import DialogPanel from './DialogPanel.vue';
import OperationFeedback from './OperationFeedback.vue';
import PageControls from './PageControls.vue';

const props = defineProps<{ host: Host }>();
const emit = defineEmits<{ close: [] }>();
const { can } = useSession();
const { pending, failure, success, execute } = useOperation();
const credentials = shallowRef<CredentialPage>({ items: [], total: 0, page: 1, size: 10 });
const issued = shallowRef<IssuedCredential | null>(null);
const page = ref(1);
let secretGeneration = 0;
let mounted = false;

/** 在具有读取权限时查询当前主机的凭证元数据，不查询秘密原文。 */
async function loadCredentials(): Promise<void> {
  if (can('credential:read'))
    credentials.value = await listHostCredentials(props.host.id, { page: page.value, size: 10 });
}

/** 立即清除一次性凭证原文，并递增展示代次以拒绝迟到的签发响应。 */
function forgetSecret(): void {
  secretGeneration += 1;
  issued.value = null;
}
/** 页面隐藏时撤去凭证原文，恢复可见后也不重新展示已清除的秘密。 */
function forgetOnHidden(): void {
  if (document.hidden) forgetSecret();
}

onMounted(() => {
  mounted = true;
  document.addEventListener('visibilitychange', forgetOnHidden);
  window.addEventListener('pagehide', forgetSecret);
  void execute(loadCredentials);
});
// 离开组件时清除秘密并解除监听，原文不能从后续异步响应恢复。
onBeforeUnmount(() => {
  mounted = false;
  forgetSecret();
  document.removeEventListener('visibilitychange', forgetOnHidden);
  window.removeEventListener('pagehide', forgetSecret);
});
watch(() => props.host.id, forgetSecret, { flush: 'sync' });

/** 签发一次性主机注册凭证，仅允许当前挂载且可见的展示代次接收原文。 */
function issueCredential(): void {
  void execute(async () => {
    const issuanceGeneration = secretGeneration;
    const credential = await issueHostCredential(props.host.id);
    // 用户隐藏或关闭后即使请求成功，也不能恢复一次性凭证原文。
    if (!mounted || document.hidden || issuanceGeneration !== secretGeneration) return;
    issued.value = credential;
    await loadCredentials();
  });
}

/** 撤销指定注册凭证；若正在展示该凭证，立即清除其原文。 */
function revokeCredential(credential: CredentialMetadata): void {
  void execute(async () => {
    await revokeHostCredential(props.host.id, credential.id);
    if (issued.value?.metadata.id === credential.id) forgetSecret();
    await loadCredentials();
    success.value = '注册凭证已撤销。';
  });
}

/** 切换列表页码，并按照当前筛选条件重新查询。 */
function changePage(nextPage: number): void {
  page.value = nextPage;
  void execute(loadCredentials);
}

const statusLabels: Record<string, string> = {
  ISSUED: '待使用',
  CONSUMED: '已消费',
  REVOKED: '已撤销',
  EXPIRED: '已过期'
};
</script>

<template>
  <DialogPanel :title="`${host.name} · 注册凭证`" :busy="pending" @close="emit('close')">
    <p class="muted">凭证绑定此主机、10 分钟有效且只能消费一次。签发不会使主机上线。</p>
    <div v-if="issued" class="secret-panel" role="region" aria-label="一次性注册凭证">
      <strong>请立即保存，仅在本次展示</strong>
      <p>关闭窗口、切换标签页或隐藏后无法再次查询原文。请勿截图或发送到聊天、日志。</p>
      <label class="field-label"
        >注册凭证<el-input
          type="textarea"
          :model-value="issued.secret"
          readonly
          :rows="3"
          autocomplete="off"
          spellcheck="false"
        />
      </label>
      <p class="fine-print">到期时间：{{ new Date(issued.metadata.expiresAt).toLocaleString() }}</p>
      <el-button native-type="button" @click="forgetSecret">我已保存，隐藏原文</el-button>
    </div>
    <div class="button-row">
      <el-button
        type="primary"
        v-if="can('credential:issue')"
        class="primary"
        native-type="button"
        :disabled="pending || !!issued"
        @click="issueCredential"
      >
        签发注册凭证
      </el-button>
      <el-button
        v-if="can('credential:read')"
        native-type="button"
        :disabled="pending"
        @click="execute(loadCredentials)"
      >
        刷新元数据
      </el-button>
    </div>
    <OperationFeedback :failure="failure" :success="success" />
    <template v-if="can('credential:read')">
      <div class="table-scroll">
        <el-table :data="credentials.items">
          <!-- @vue-generic {CredentialMetadata} -->
          <el-table-column label="凭证编号"
            ><template #default="{ row: credential }"
              ><span class="mono break-anywhere">{{ credential.id }}</span></template
            ></el-table-column
          >
          <!-- @vue-generic {CredentialMetadata} -->
          <el-table-column label="状态"
            ><template #default="{ row: credential }">
              <span class="status-pill">{{ statusLabels[credential.status] }}</span>
            </template></el-table-column
          >
          <!-- @vue-generic {CredentialMetadata} -->
          <el-table-column label="到期时间"
            ><template #default="{ row: credential }">{{
              new Date(credential.expiresAt).toLocaleString()
            }}</template></el-table-column
          >
          <!-- @vue-generic {CredentialMetadata} -->
          <el-table-column label="操作"
            ><template #default="{ row: credential }">
              <el-button
                link
                type="danger"
                v-if="can('credential:revoke') && credential.status === 'ISSUED'"
                class="danger-link"
                native-type="button"
                :disabled="pending"
                @click="revokeCredential(credential)"
              >
                撤销
              </el-button>
            </template></el-table-column
          >
          <template #empty
            ><span v-if="!pending &amp;&amp; !failure &amp;&amp; !credentials.items.length"
              >暂无注册凭证</span
            ></template
          >
        </el-table>
      </div>
      <PageControls
        :page="page"
        :size="credentials.size"
        :total="credentials.total"
        :pending="pending"
        @page="changePage"
      />
    </template>
  </DialogPanel>
</template>
