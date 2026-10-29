// 状态刷新适配：VueUse 拥有计时器和监听生命周期，项目只定义刷新与陈旧规则。
import { onMounted, ref } from 'vue';
import { useEventListener, useIntervalFn, useTimeoutFn } from '@vueuse/core';
import { useOperation } from './operation';

/** 十秒刷新且不自动重试；状态只留在组件内存，不建立共享查询缓存。 */
export function useLiveRefresh(load: () => Promise<void>) {
  const operation = useOperation();
  const stale = ref(true);
  const updatedAt = ref<Date | null>(null);
  const slowRefresh = useTimeoutFn(disconnected, 5_000, { immediate: false });
  const polling = useIntervalFn(refresh, 10_000, { immediate: false });

  /** 慢请求、失败或完成时已隐藏离线，都不能把旧状态标为新鲜。 */
  async function loadCurrent(): Promise<void> {
    let completed = false;
    slowRefresh.start();
    try {
      await load();
      completed = true;
      stale.value = document.hidden || !navigator.onLine;
      updatedAt.value = new Date();
    } finally {
      slowRefresh.stop();
      if (!completed) stale.value = true;
    }
  }

  /** 只在页面可见并在线时读取；等待中的操作拒绝重复发起。 */
  function refresh(): void {
    if (!document.hidden && navigator.onLine) void operation.execute(loadCurrent);
    else stale.value = true;
  }

  /** 陈旧只影响展示质量，不修改服务端权威在线状态。 */
  function disconnected(): void {
    stale.value = true;
  }

  useEventListener(window, 'offline', disconnected);
  useEventListener(window, 'online', refresh);
  useEventListener(document, 'visibilitychange', refresh);
  onMounted(() => {
    refresh();
    polling.resume();
  });
  return { ...operation, stale, updatedAt, refresh };
}
