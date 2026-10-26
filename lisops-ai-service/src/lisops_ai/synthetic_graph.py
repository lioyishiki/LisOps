"""仅用于链路与预算验证的合成 LangGraph，不调用模型或运维工具。"""
import asyncio
from typing import TypedDict

from langgraph.graph import END, START, StateGraph


class SyntheticState(TypedDict):
    """约束合成图节点间共享状态，只包含用例类型、准备标记和合成摘要。

    Attributes:
        case_type: CPU、MEMORY 或 DISK 合成用例类型。
        prepared: 准备节点是否已执行。
        summary: 结论节点生成的合成链路检查摘要。
    """

    case_type: str
    prepared: bool
    summary: str


async def prepare_synthetic(state: SyntheticState) -> dict:
    """异步标记合成输入已准备，用于验证图节点调度与状态传递。

    Args:
        state: 当前合成图状态；准备节点不读取其已有字段。

    Returns:
        只更新 prepared 为 True 的图状态增量。
    """
    await asyncio.sleep(0)
    return {"prepared": True}


async def conclude_synthetic(state: SyntheticState) -> dict:
    """生成明确标为合成链路检查的摘要，不形成真实运维诊断结论。

    Args:
        state: 包含待检查 case_type 的当前合成图状态。

    Returns:
        仅含合成摘要的图状态增量，明确标识不是真实诊断结论。
    """
    await asyncio.sleep(0)
    return {"summary": f"SYNTHETIC_ONLY: {state['case_type']} transport check"}


def compile_synthetic_graph():
    """编译准备到结论的两节点 LangGraph，用于验证流式传输和执行预算。

    Returns:
        连接 START、prepare、conclude 与 END 的已编译合成状态图。
    """
    graph = StateGraph(SyntheticState)
    graph.add_node("prepare", prepare_synthetic)
    graph.add_node("conclude", conclude_synthetic)
    graph.add_edge(START, "prepare")
    graph.add_edge("prepare", "conclude")
    graph.add_edge("conclude", END)
    return graph.compile()
