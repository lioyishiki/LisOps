<script setup lang="ts">
// 授权探针选择器：分页读取可见资源，业务页不能通过手填主机标识扩大范围。
import { onMounted, ref, shallowRef } from 'vue';
import { listAgents } from '../api/agents';
import { useOperation } from '../composables/operation';
import type { Agent, AgentPage } from '../generated/identity-hosts-api';
import OperationFeedback from './OperationFeedback.vue';
import PageControls from './PageControls.vue';

const emit = defineEmits<{ select: [agent: Agent | null] }>();
defineProps<{ disabled?: boolean }>();
const agents = shallowRef<AgentPage>({ items: [], total: 0, page: 1, size: 20 });
const selected = ref('');
const { pending, failure, execute } = useOperation();

/** 读取指定页并清除上一页资源，阻止迟到数据继续关联到旧主机。 */
async function load(page = 1): Promise<void> {
  selected.value = '';
  emit('select', null);
  agents.value = await listAgents({ page, size: 20, sort: 'name', order: 'asc' });
  if (agents.value.items[0]) {
    selected.value = agents.value.items[0].id;
    choose();
  }
}

/** 仅从服务器当前页中选择探针，父页据此绑定主机和探针身份。 */
function choose(): void {
  emit('select', agents.value.items.find((agent) => agent.id === selected.value) ?? null);
}
onMounted(() => execute(() => load()));
</script>

<template>
  <div class="card resource-selector">
    <label class="field-label"
      >主机 / 探针
      <el-select v-model="selected" :disabled="pending || disabled" @change="choose">
        <el-option value="" disabled :label="'请选择授权范围内的探针'" />
        <el-option
          v-for="agent in agents.items"
          :key="agent.id"
          :value="agent.id"
          :label="`${agent.name} · ${agent.platform} · ${agent.status}`"
        />
      </el-select>
    </label>
    <OperationFeedback :failure="failure" />
    <p v-if="!pending && !failure && !agents.total" class="muted">
      暂无可见探针。请先登记主机并注册探针。
    </p>
    <PageControls
      v-if="agents.total > agents.size"
      :page="agents.page"
      :size="agents.size"
      :total="agents.total"
      :pending="pending || !!disabled"
      @page="(page) => execute(() => load(page))"
    />
  </div>
</template>
