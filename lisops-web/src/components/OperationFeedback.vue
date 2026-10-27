<script setup lang="ts">
// 操作反馈组件：展示安全的错误消息、请求关联信息和成功提示。
import { ApiError } from '../api/client';
defineProps<{ failure: Error | null; success?: string }>();
</script>

<template>
  <div v-if="failure" class="notice danger" role="alert">
    {{ failure.message }}
    <small v-if="failure instanceof ApiError && failure.requestId"
      >请求编号：{{ failure.requestId }}</small
    >
  </div>
  <p v-else-if="success" class="notice positive" role="status">{{ success }}</p>
</template>
