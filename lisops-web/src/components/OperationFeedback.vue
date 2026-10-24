<script setup lang="ts">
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
