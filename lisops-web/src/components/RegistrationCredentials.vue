<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, shallowRef, watch } from 'vue';
import { queryString, request } from '../api/client';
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
const basePath = computed(() => `/hosts/${props.host.id}/registration-credentials`);
let secretGeneration = 0;
let mounted = false;

async function loadCredentials(): Promise<void> {
  if (can('credential:read'))
    credentials.value = await request(
      basePath.value + queryString({ page: page.value, size: 10 }),
      'CredentialPage'
    );
}

function forgetSecret(): void {
  secretGeneration += 1;
  issued.value = null;
}
function forgetOnHidden(): void {
  if (document.hidden) forgetSecret();
}

onMounted(() => {
  mounted = true;
  document.addEventListener('visibilitychange', forgetOnHidden);
  window.addEventListener('pagehide', forgetSecret);
  void execute(loadCredentials);
});
onBeforeUnmount(() => {
  mounted = false;
  forgetSecret();
  document.removeEventListener('visibilitychange', forgetOnHidden);
  window.removeEventListener('pagehide', forgetSecret);
});
watch(() => props.host.id, forgetSecret, { flush: 'sync' });

function issueCredential(): void {
  void execute(async () => {
    const issuanceGeneration = secretGeneration;
    const credential = await request(basePath.value, 'IssuedCredential', { method: 'POST', body: {} });
    if (!mounted || document.hidden || issuanceGeneration !== secretGeneration) return;
    issued.value = credential;
    await loadCredentials();
  });
}

function revokeCredential(credential: CredentialMetadata): void {
  void execute(async () => {
    await request(`${basePath.value}/${credential.id}`, 'CredentialMetadata', { method: 'DELETE' });
    if (issued.value?.metadata.id === credential.id) forgetSecret();
    await loadCredentials();
    success.value = '注册凭证已撤销。';
  });
}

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
      <label
        >注册凭证<textarea
          :value="issued.secret"
          readonly
          rows="3"
          autocomplete="off"
          spellcheck="false"
        />
      </label>
      <p class="fine-print">到期时间：{{ new Date(issued.metadata.expiresAt).toLocaleString() }}</p>
      <button type="button" @click="forgetSecret">我已保存，隐藏原文</button>
    </div>
    <div class="button-row">
      <button
        v-if="can('credential:issue')"
        class="primary"
        type="button"
        :disabled="pending || !!issued"
        @click="issueCredential"
      >
        签发注册凭证
      </button>
      <button
        v-if="can('credential:read')"
        type="button"
        :disabled="pending"
        @click="execute(loadCredentials)"
      >
        刷新元数据
      </button>
    </div>
    <OperationFeedback :failure="failure" :success="success" />
    <template v-if="can('credential:read')">
      <div class="table-scroll">
        <table>
          <thead>
            <tr>
              <th>凭证编号</th>
              <th>状态</th>
              <th>到期时间</th>
              <th>操作</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="credential in credentials.items" :key="credential.id">
              <td class="mono break-anywhere">{{ credential.id }}</td>
              <td>
                <span class="status-pill">{{ statusLabels[credential.status] }}</span>
              </td>
              <td>{{ new Date(credential.expiresAt).toLocaleString() }}</td>
              <td>
                <button
                  v-if="can('credential:revoke') && credential.status === 'ISSUED'"
                  class="danger-link"
                  type="button"
                  :disabled="pending"
                  @click="revokeCredential(credential)"
                >
                  撤销
                </button>
              </td>
            </tr>
            <tr v-if="!pending && !failure && !credentials.items.length">
              <td colspan="4" class="empty-cell">暂无注册凭证</td>
            </tr>
          </tbody>
        </table>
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
