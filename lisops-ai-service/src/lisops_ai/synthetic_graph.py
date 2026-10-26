# 仅用于链路与预算验证的合成 LangGraph，不调用模型或运维工具。
import asyncio
from typing import TypedDict

from langgraph.graph import END, START, StateGraph


# 约束合成图节点间共享状态，只包含用例类型、准备标记和合成摘要。
class SyntheticState(TypedDict):
    case_type: str
    prepared: bool
    summary: str


# 异步标记合成输入已准备，用于验证图节点调度与状态传递。
async def prepare_synthetic(state: SyntheticState) -> dict:
    await asyncio.sleep(0)
    return {"prepared": True}


# 生成明确标为合成链路检查的摘要，不形成真实运维诊断结论。
async def conclude_synthetic(state: SyntheticState) -> dict:
    await asyncio.sleep(0)
    return {"summary": f"SYNTHETIC_ONLY: {state['case_type']} transport check"}


# 编译准备到结论的两节点 LangGraph，用于验证流式传输和执行预算。
def compile_synthetic_graph():
    graph = StateGraph(SyntheticState)
    graph.add_node("prepare", prepare_synthetic)
    graph.add_node("conclude", conclude_synthetic)
    graph.add_edge(START, "prepare")
    graph.add_edge("prepare", "conclude")
    graph.add_edge("conclude", END)
    return graph.compile()
