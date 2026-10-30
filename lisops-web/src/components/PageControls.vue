<script setup lang="ts">
// 分页状态属于页面；组件库负责页码、禁用态和键盘交互。
defineProps<{ page: number; size: number; total: number; pending: boolean }>();
defineEmits<{ page: [page: number] }>();
</script>

<template>
  <el-pagination
    class="pagination"
    :current-page="page"
    :page-size="size"
    :total="total"
    :disabled="pending"
    layout="total, prev, pager, next"
    @current-change="$emit('page', $event)"
  />
</template>
