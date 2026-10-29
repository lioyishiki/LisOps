<script setup lang="ts">
// 主机编辑入口：复用同一表单创建资产或携带版本号更新已有资产。
import ValidatedForm from './ValidatedForm.vue';
import { reactive } from 'vue';
import { createHost, updateHost } from '../api/hosts';
import { useOperation } from '../composables/operation';
import type { Host, HostGroup } from '../generated/identity-hosts-api';
import DialogPanel from './DialogPanel.vue';
import OperationFeedback from './OperationFeedback.vue';

const props = defineProps<{ host: Host | null; groups: HostGroup[] }>();
const emit = defineEmits<{ close: []; saved: [] }>();
const { pending, failure, execute } = useOperation();
const form = reactive({
  identifier: props.host?.identifier ?? '',
  name: props.host?.name ?? '',
  address: props.host?.address ?? '',
  description: props.host?.description ?? '',
  platform: props.host?.platform ?? 'LINUX',
  groupId: props.host?.groupId ?? ''
});

/** 创建主机或携带已有版本更新主机，保存成功后通知列表刷新。 */
function saveHost(): void {
  void execute(async () => {
    const payload = { ...form, groupId: form.groupId || null };
    if (props.host) await updateHost(props.host.id, { ...payload, version: props.host.version });
    else await createHost(payload);
    emit('saved');
  });
}
</script>

<template>
  <DialogPanel :title="host ? '编辑主机' : '登记主机'" :busy="pending" @close="emit('close')">
    <p class="muted">登记只保存资产信息，不扫描网络、不连接设备。新主机为未注册状态。</p>
    <ValidatedForm :model="form" class="form-stack" @submit.prevent="saveHost">
      <div class="form-grid">
        <el-form-item
          label="唯一标识"
          prop="identifier"
          :rules="[
            { required: true, message: '请填写唯一标识', trigger: 'change' },
            { max: 64, message: '唯一标识最多64个字符', trigger: 'blur' },
            {
              pattern: '^(?:[A-Za-z0-9][A-Za-z0-9._-]{0,63})$',
              message: '唯一标识格式不符合要求',
              trigger: 'blur'
            }
          ]"
          ><el-input
            v-model="form.identifier"
            required
            maxlength="64"
            pattern="[A-Za-z0-9][A-Za-z0-9._-]{0,63}"
            autocomplete="off"
        /></el-form-item>
        <el-form-item
          label="主机名称"
          prop="name"
          :rules="[
            { required: true, message: '请填写主机名称', trigger: 'change' },
            { max: 128, message: '主机名称最多128个字符', trigger: 'blur' }
          ]"
          ><el-input v-model="form.name" required maxlength="128"
        /></el-form-item>
      </div>
      <el-form-item
        label="地址"
        prop="address"
        :rules="[
          { required: true, message: '请填写地址', trigger: 'change' },
          { max: 253, message: '地址最多253个字符', trigger: 'blur' }
        ]"
        ><el-input
          v-model="form.address"
          required
          maxlength="253"
          placeholder="DNS 名称、IPv4 或 IPv6"
      /></el-form-item>
      <div class="form-grid">
        <el-form-item label="平台" prop="platform"
          ><el-select v-model="form.platform">
            <el-option value="LINUX" :label="'Linux'" />
            <el-option value="WINDOWS" :label="'Windows'" /> </el-select
        ></el-form-item>
        <el-form-item label="所属分组" prop="groupId"
          ><el-select v-model="form.groupId">
            <el-option value="" :label="'未分组'" />
            <el-option
              v-if="host?.groupId && !groups.some((group) => group.id === host?.groupId)"
              :value="host.groupId"
              :label="host.groupId"
            />
            <el-option
              v-for="group in groups"
              :key="group.id"
              :value="group.id"
              :label="`${group.name}`"
            /> </el-select
        ></el-form-item>
      </div>
      <el-form-item
        label="说明"
        prop="description"
        :rules="[{ max: 1000, message: '说明最多1000个字符', trigger: 'blur' }]"
        ><el-input type="textarea" v-model="form.description" :rows="3" maxlength="1000"
      /></el-form-item>
      <OperationFeedback :failure="failure" />
      <div class="form-actions">
        <el-button native-type="button" :disabled="pending" @click="emit('close')">取消</el-button
        ><el-button type="primary" class="primary" native-type="submit" :disabled="pending">
          {{ pending ? '正在保存…' : '保存主机' }}
        </el-button>
      </div>
    </ValidatedForm>
  </DialogPanel>
</template>
