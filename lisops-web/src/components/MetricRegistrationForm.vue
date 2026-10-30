<script setup lang="ts">
// 显式映射登记入口：只登记用户指定的挂载或网卡，不自动发现整台主机的目录和接口。
import ValidatedForm from './ValidatedForm.vue';
import { reactive } from 'vue';
import { registerMetricDimension } from '../api/metrics';
import { useOperation } from '../composables/operation';
import type { Agent } from '../generated/identity-hosts-api';
import OperationFeedback from './OperationFeedback.vue';

const props = defineProps<{ agent: Agent }>();
const emit = defineEmits<{ registered: [] }>();
const form = reactive({
  dimension: 'mount' as 'mount' | 'device',
  alias: '',
  canonicalTarget: '',
  deviceIdentity: '',
  filesystemBytes: '' as number | ''
});
const { pending, failure, success, execute } = useOperation();

/** 登记不可变映射，重放相同配置幂等，路径或设备变化由服务端拒绝。 */
function register(): void {
  void execute(async () => {
    await registerMetricDimension(props.agent.hostId, {
      agentId: props.agent.id,
      ...form,
      filesystemBytes: form.filesystemBytes ? Number(form.filesystemBytes) : null
    });
    success.value = '采集维度已登记，请确保探针本地配置中的别名、路径及设备身份一致。';
    emit('registered');
  });
}
</script>

<template>
  <details class="card">
    <summary>登记采集维度</summary>
    <p class="muted">
      映射不可覆盖。磁盘填写真实规范路径及设备身份；网络填写批准的接口或
      aggregate。平台登记与探针配置须一致。
    </p>
    <ValidatedForm :model="form" class="form-grid" @submit.prevent="register">
      <el-form-item label="类型" prop="dimension"
        ><el-select v-model="form.dimension"
          ><el-option value="mount" :label="'磁盘挂载'" /><el-option
            value="device"
            :label="'网络接口 / 聚合'" /></el-select
      ></el-form-item>
      <el-form-item
        label="稳定别名"
        prop="alias"
        :rules="[
          { required: true, message: '请填写稳定别名', trigger: 'change' },
          { max: 64, message: '稳定别名最多64个字符', trigger: 'blur' },
          {
            pattern: '^(?:[a-z][a-z0-9_]{0,63})$',
            message: '稳定别名格式不符合要求',
            trigger: 'blur'
          }
        ]"
        ><el-input
          v-model="form.alias"
          required
          pattern="[a-z][a-z0-9_]{0,63}"
          maxlength="64"
          placeholder="root / aggregate / ops_test"
      /></el-form-item>
      <el-form-item
        label="规范采集目标"
        prop="canonicalTarget"
        :rules="[
          { required: true, message: '请填写规范采集目标', trigger: 'change' },
          { max: 1024, message: '规范采集目标最多1024个字符', trigger: 'blur' }
        ]"
        ><el-input v-model="form.canonicalTarget" required maxlength="1024"
      /></el-form-item>
      <el-form-item
        label="真实设备身份"
        prop="deviceIdentity"
        :rules="[
          { required: true, message: '请填写真实设备身份', trigger: 'change' },
          { max: 256, message: '真实设备身份最多256个字符', trigger: 'blur' }
        ]"
        ><el-input v-model="form.deviceIdentity" required maxlength="256"
      /></el-form-item>
      <el-form-item
        label="测试文件系统容量（字节，可选）"
        prop="filesystemBytes"
        :rules="[
          {
            min: 1,
            type: 'number',
            message: '测试文件系统容量（字节，可选）至少1',
            trigger: 'blur'
          },
          {
            max: 268435456,
            type: 'number',
            message: '测试文件系统容量（字节，可选）最多268435456',
            trigger: 'blur'
          }
        ]"
        ><el-input v-model.number="form.filesystemBytes" type="number" min="1" max="268435456"
      /></el-form-item>
      <div><el-button native-type="submit" :disabled="pending">登记映射</el-button></div>
    </ValidatedForm>
    <OperationFeedback :failure="failure" :success="success" />
  </details>
</template>
