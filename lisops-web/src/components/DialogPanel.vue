<script setup lang="ts">
// 通用模态容器：挂载时打开原生对话框，并将关闭意图交给父组件处理。
import { onMounted, ref } from 'vue';
defineProps<{ title: string; busy?: boolean }>();
const emit = defineEmits<{ close: [] }>();
const dialog = ref<HTMLDialogElement | null>(null);
onMounted(() => dialog.value?.showModal());
</script>

<template>
  <dialog
    ref="dialog"
    class="dialog-panel"
    aria-labelledby="dialog-title"
    @cancel.prevent="!busy && emit('close')"
  >
    <header class="panel-heading">
      <h2 id="dialog-title">{{ title }}</h2>
      <button type="button" :disabled="busy" aria-label="关闭" @click="emit('close')">关闭</button>
    </header>
    <slot />
  </dialog>
</template>
