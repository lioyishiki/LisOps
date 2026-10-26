// 状态刷新入口：按可见性和网络状态轮询，并将失败、慢响应或隐藏期间的数据标为陈旧。
import { onBeforeUnmount, onMounted, ref } from 'vue';
import { useOperation } from './operation';

/** 为页面提供十秒轮询、手动刷新和陈旧提示，并在卸载时解除监听。 */
export function useLiveRefresh(load: () => Promise<void>) {
  const operation = useOperation();
  const stale = ref(true);
  const updatedAt = ref<Date | null>(null);
  let timer: ReturnType<typeof setInterval>;
  let slowRefresh: ReturnType<typeof setTimeout>;

  /** 执行一次受控刷新，五秒未完成即标记陈旧，完成后仍检查页面与网络状态。 */
  async function loadCurrent(): Promise<void> {
    let completed = false;
    // 服务无响应时不能让上次 ONLINE 状态无限保持为新鲜数据。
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

  /** 仅在页面可见且浏览器在线时发起刷新，其余情况保留数据陈旧标记。 */
  function refresh(): void {
    if (!document.hidden && navigator.onLine) void operation.execute(loadCurrent);
    else stale.value = true;
  }

  /** 将已有展示数据标记为待确认，不在客户端推算探针实际在线状态。 */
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
  // 轮询与页面事件由组件生命周期拥有，卸载时必须一并解除。
  onBeforeUnmount(() => {
    clearInterval(timer);
    clearTimeout(slowRefresh);
    window.removeEventListener('offline', disconnected);
    window.removeEventListener('online', refresh);
    document.removeEventListener('visibilitychange', refresh);
  });

  return { ...operation, stale, updatedAt, refresh };
}
