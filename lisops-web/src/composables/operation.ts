// 页面操作状态：串行执行交互动作，统一维护等待、失败和成功提示。
import { ref, shallowRef } from 'vue';
import { ApiError, ContractError, TransportError } from '../api/client';

/** 创建一组独立操作状态，避免重复点击并集中展示预期的业务或网络错误。 */
export function useOperation() {
  const pending = ref(false);
  const failure = shallowRef<ApiError | ContractError | TransportError | null>(null);
  const success = ref('');

  /** 在没有待完成操作时执行动作，保留预期错误并始终恢复等待状态。 */
  async function execute(action: () => Promise<void>): Promise<void> {
    if (pending.value) return;
    pending.value = true;
    failure.value = null;
    success.value = '';
    try {
      await action();
    } catch (caught) {
      if (!(
        caught instanceof ApiError ||
        caught instanceof ContractError ||
        caught instanceof TransportError
      ))
        throw caught;
      failure.value = caught;
    } finally {
      pending.value = false;
    }
  }

  return { pending, failure, success, execute };
}
