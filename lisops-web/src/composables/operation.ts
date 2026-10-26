import { ref, shallowRef } from 'vue';
import { ApiError, ContractError, TransportError } from '../api/client';

export function useOperation() {
  const pending = ref(false);
  const failure = shallowRef<ApiError | ContractError | TransportError | null>(null);
  const success = ref('');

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
