<script setup lang="ts">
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
