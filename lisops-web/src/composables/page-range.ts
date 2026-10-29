// 分页范围规则：总量收缩时保留至少一页，具体请求和选择清理由页面拥有。

/** 空结果保留第一页；合法页不变；超过末页时回退到最后一页。 */
export function availablePage(page: number, total: number, size: number): number {
  return Math.min(page, Math.max(1, Math.ceil(total / size)));
}
