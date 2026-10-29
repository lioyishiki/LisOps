// 响应代次：页面切换资源或完成写入后，使更早发起的读取失去回填资格。

/** 创建局部代次计数；不持有业务数据，也不替代调用方的生命周期约束。 */
export function createResponseGeneration() {
  let generation = 0;
  return {
    /** 捕获读取发起时的资源代次。 */
    current: () => generation,
    /** 资源或权威状态变化后作废更早读取。 */
    invalidate: () => { generation += 1; },
    /** 仅当前代次的响应可以回填对应页面状态。 */
    isCurrent: (expected: number) => expected === generation
  };
}
