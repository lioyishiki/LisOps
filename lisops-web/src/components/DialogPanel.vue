<script setup lang="ts">
// 对话框统一管理焦点和销毁；等待期间禁止关闭，避免遗失进行中的操作。
defineProps<{ title: string; busy?: boolean }>();
const emit = defineEmits<{ close: [] }>();
</script>

<template>
  <el-dialog
    :model-value="true"
    :title="title"
    class="dialog-panel"
    :show-close="!busy"
    :close-on-press-escape="!busy"
    :close-on-click-modal="false"
    destroy-on-close
    append-to-body
    @close="emit('close')"
    ><slot
  /></el-dialog>
</template>
