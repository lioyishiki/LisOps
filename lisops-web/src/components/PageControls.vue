<script setup lang="ts">
defineProps<{ page: number; size: number; total: number; pending: boolean }>();
defineEmits<{ page: [page: number] }>();
</script>

<template>
  <div class="pagination">
    <span>共 {{ total }} 条 · 第 {{ page }} / {{ Math.max(1, Math.ceil(total / size)) }} 页</span>
    <div class="button-row">
      <button type="button" :disabled="pending || page <= 1" @click="$emit('page', page - 1)">
        上一页
      </button>
      <button
        type="button"
        :disabled="pending || page * size >= total"
        @click="$emit('page', page + 1)"
      >
        下一页
      </button>
    </div>
  </div>
</template>
