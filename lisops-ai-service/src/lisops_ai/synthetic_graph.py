import asyncio
from typing import TypedDict

from langgraph.graph import END, START, StateGraph


class SyntheticState(TypedDict):
    case_type: str
    prepared: bool
    summary: str


async def prepare_synthetic(state: SyntheticState) -> dict:
    await asyncio.sleep(0)
    return {"prepared": True}


async def conclude_synthetic(state: SyntheticState) -> dict:
    await asyncio.sleep(0)
    return {"summary": f"SYNTHETIC_ONLY: {state['case_type']} transport check"}


def compile_synthetic_graph():
    graph = StateGraph(SyntheticState)
    graph.add_node("prepare", prepare_synthetic)
    graph.add_node("conclude", conclude_synthetic)
    graph.add_edge(START, "prepare")
    graph.add_edge("prepare", "conclude")
    graph.add_edge("conclude", END)
    return graph.compile()
