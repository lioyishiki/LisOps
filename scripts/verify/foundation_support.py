"""仅在运行时使用的私有配置和有界客户端连接故障代理。"""
from __future__ import annotations

import asyncio
from dataclasses import dataclass
import json
from pathlib import Path
import threading


# 只在内存读取私有环境赋值，拒绝重复键或缺少等号的行。
def private_environment(path: Path) -> dict[str, str]:
    assignments = {}
    for line in path.read_text(encoding="utf-8-sig").splitlines():
        if line and not line.startswith("#"):
            name, separator, credential = line.partition("=")
            if not separator or name in assignments:
                raise ValueError("PRIVATE_ENVIRONMENT_ASSIGNMENT_INVALID")
            assignments[name] = credential
    return assignments


# 保存用户指定的既有基础设施位置和身份引用，供运行时复用。
@dataclass(frozen=True)
class ExistingInfrastructure:
    directory: Path
    project: str
    environment_file: Path
    admin_database: str
    broker_username: str
    broker_vhost: str
    s3_access_key: str

    # 从指定配置读取既有基础设施引用，不复制私有环境文件。
    @classmethod
    def from_file(cls, path: Path) -> ExistingInfrastructure:
        configuration = json.loads(path.read_text(encoding="utf-8-sig"))
        return cls(Path(configuration["directory"]), configuration["project"],
                   Path(configuration["environmentFile"]), configuration["adminDatabase"],
                   configuration["brokerUsername"], configuration["brokerVhost"], configuration["s3AccessKey"])


class ConnectionFaultProxy:
    """只向测试客户端连接注入故障，共享依赖继续运行。"""
    # 建立独立事件循环与线程，初始化允许连接和 socket 所有权状态。
    def __init__(self, target_port: int, listen_port: int):
        self.target_port = target_port
        self.listen_port = listen_port
        self.allowed = True
        self.loop = asyncio.new_event_loop()
        self.server = None
        self.writers = set()
        self.closed = False
        self.thread = threading.Thread(target=self._serve, daemon=True)

    # 在代理专用线程中运行事件循环，隔离主验收流程。
    def _serve(self) -> None:
        asyncio.set_event_loop(self.loop)
        self.loop.run_forever()

    # 在允许状态下转发本次客户端双向流量，并统一关闭双方连接。
    async def _accept(self, client_reader, client_writer) -> None:
        if not self.allowed:
            client_writer.close()
            return
        upstream_writer = None
        try:
            upstream_reader, upstream_writer = await asyncio.open_connection("127.0.0.1", self.target_port)
            if not self.allowed:
                return
            self.writers.update((client_writer, upstream_writer))
            await asyncio.gather(self._copy(client_reader, upstream_writer), self._copy(upstream_reader, client_writer))
        except (ConnectionError, OSError):
            # 断连正是故障代理模拟的结果；退出后仍由 finally 关闭并移除双方 socket。
            pass
        finally:
            for writer in (client_writer, upstream_writer):
                if writer is not None:
                    self.writers.discard(writer)
                    writer.close()

    # 转发一个方向的字节流，读到结束后关闭对应输出连接。
    @staticmethod
    async def _copy(reader, writer) -> None:
        while packet := await reader.read(65536):
            writer.write(packet)
            await writer.drain()
        writer.close()

    # 启动代理线程并有界等待回环监听创建完成。
    def start(self) -> None:
        self.thread.start()
        # 在代理事件循环内创建回环 TCP 监听。
        async def listen():
            self.server = await asyncio.start_server(self._accept, "127.0.0.1", self.listen_port)
        asyncio.run_coroutine_threadsafe(listen(), self.loop).result(timeout=5)

    # 禁止后续连接并在代理循环内关闭已登记连接，模拟仅客户端链路故障。
    def disconnect(self) -> None:
        self.allowed = False
        # 关闭当前登记 socket 的快照，避免遍历期间集合变化。
        async def disconnect_clients():
            for writer in tuple(self.writers):
                writer.close()
        # 所有连接操作回到代理自己的事件循环，主线程仅有界等待完成。
        asyncio.run_coroutine_threadsafe(disconnect_clients(), self.loop).result(timeout=5)

    # 恢复接收连接，由真实客户端自己的重连机制恢复业务。
    def reconnect(self) -> None:
        self.allowed = True

    # 幂等关闭监听、连接与后台任务，并有界等待线程终止。
    def close(self) -> None:
        if self.closed:
            return
        self.closed = True
        # 在代理循环内关闭全部自有资源，并等待取消的后台任务结束。
        async def stop():
            self.server.close()
            await self.server.wait_closed()
            for writer in tuple(self.writers):
                writer.close()
            pending = [task for task in asyncio.all_tasks() if task is not asyncio.current_task()]
            for task in pending:
                task.cancel()
            await asyncio.gather(*pending, return_exceptions=True)
        asyncio.run_coroutine_threadsafe(stop(), self.loop).result(timeout=5)
        self.loop.call_soon_threadsafe(self.loop.stop)
        self.thread.join(timeout=5)
        if self.thread.is_alive():
            raise RuntimeError("FAULT_PROXY_THREAD_DID_NOT_STOP")
        self.loop.close()
