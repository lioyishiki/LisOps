import { onBeforeUnmount, onMounted, ref } from 'vue';
import { useOperation } from './operation';

export function useLiveRefresh(load: () => Promise<void>) {
  const operation = useOperation();
  const stale = ref(true);
  const updatedAt = ref<Date | null>(null);
  let timer: ReturnType<typeof setInterval>;
  let slowRefresh: ReturnType<typeof setTimeout>;

  async function loadCurrent(): Promise<void> {
    let completed = false;
    slowRefresh = setTimeout(disconnected, 5_000);
    try {
      await load();
      completed = true;
      stale.value = document.hidden || !navigator.onLine;
      updatedAt.value = new Date();
    } finally {
      clearTimeout(slowRefresh);
      if (!completed) stale.value = true;
    }
  }

  function refresh(): void {
    if (!document.hidden && navigator.onLine) void operation.execute(loadCurrent);
    else stale.value = true;
  }

  function disconnected(): void {
    stale.value = true;
  }

  onMounted(() => {
    refresh();
    timer = setInterval(() => {
      refresh();
    }, 10_000);
    window.addEventListener('offline', disconnected);
    window.addEventListener('online', refresh);
    document.addEventListener('visibilitychange', refresh);
  });
  onBeforeUnmount(() => {
    clearInterval(timer);
    clearTimeout(slowRefresh);
    window.removeEventListener('offline', disconnected);
    window.removeEventListener('online', refresh);
    document.removeEventListener('visibilitychange', refresh);
  });

  return { ...operation, stale, updatedAt, refresh };
}
