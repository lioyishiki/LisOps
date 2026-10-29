<script setup lang="ts">
// 表单适配：校验由 Element Plus 与 async-validator 执行，业务页面只接收合法提交。
import { ref } from 'vue';
import type { FormInstance } from 'element-plus';
defineProps<{ model: Record<string, unknown> }>();
const emit = defineEmits<{ submit: [event: Event] }>();
const form = ref<FormInstance>();

/** 失败留在当前表单展示字段错误；合法时才触发页面已有提交动作。 */
function submit(event: Event): void {
  void form.value?.validate((valid) => {
    if (valid) emit('submit', event);
  });
}
</script>

<template>
  <el-form ref="form" :model="model" label-position="top" @submit.prevent="submit"
    ><slot
  /></el-form>
</template>
