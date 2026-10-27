"""仅在运行时使用的私有配置和有界客户端连接故障代理。"""
from __future__ import annotations

import asyncio
from dataclasses import dataclass
import json
from pathlib import Path
import threading


def private_environment(path: Path) -> dict[str, str]:
    """只在内存读取私有环境赋值，拒绝重复键或缺少等号的行。

    Args:
        path: 只在内存读取的私有环境配置文件路径。

    Returns:
        变量名称到原始字符串值的字典，不执行配置内容。

    Raises:
        ValueError: 配置行缺少等号，或同一变量名称被重复声明。
    """
    assignments = {}
    for line in path.read_text(encoding="utf-8-sig").splitlines():
        if line and not line.startswith("#"):
            name, separator, credential = line.partition("=")
            if not separator or name in assignments:
                raise ValueError("PRIVATE_ENVIRONMENT_ASSIGNMENT_INVALID")
            assignments[name] = credential
    return assignments


@dataclass(frozen=True)
class ExistingInfrastructure:
    """保存用户指定的既有基础设施位置和身份引用，供运行时复用。

    Attributes:
        directory: 用户明确指定的既有 Compose 项目目录。
        project: 既有 Compose 项目名称。
        environment_file: 运行时读取的既有私有环境文件路径。
        admin_database: 管理员连接使用的数据库名称。
        broker_username: 既有 RabbitMQ 管理用户名称。
        broker_vhost: 既有 RabbitMQ 虚拟主机名称。
        s3_access_key: 既有对象存储访问键引用值。
    """

    directory: Path
    project: str
    environment_file: Path
    admin_database: str
    broker_username: str
    broker_vhost: str
    s3_access_key: str

    @classmethod
    def from_file(cls, path: Path) -> ExistingInfrastructure:
        """从指定配置读取既有基础设施引用，不复制私有环境文件。

        Args:
            path: 包含既有基础设施位置和身份引用的 JSON 配置路径。

        Returns:
            由指定 JSON 文件建立的不可变 ExistingInfrastructure 引用。
        """
        configuration = json.loads(path.read_text(encoding="utf-8-sig"))
        return cls(Path(configuration["directory"]), configuration["project"],
                   Path(configuration["environmentFile"]), configuration["adminDatabase"],
                   configuration["brokerUsername"], configuration["brokerVhost"], configuration["s3AccessKey"])


class ConnectionFaultProxy:
    """只向测试客户端连接注入故障，共享依赖继续运行。"""

    def __init__(self, target_port: int, listen_port: int):
        """建立独立事件循环与线程，初始化允许连接和 socket 所有权状态。

        Args:
            target_port: 转发到的本机既有依赖端口。
            listen_port: 本次客户端连接使用的独立本机监听端口。
        """
        self.target_port = target_port
        self.listen_port = listen_port
        self.allowed = True
        self.loop = asyncio.new_event_loop()
        self.server = None
        self.writers = set()
        self.closed = False
        self.thread = threading.Thread(target=self._serve, daemon=True)

    def _serve(self) -> None:
        """在代理专用线程中运行事件循环，隔离主验收流程。"""
        asyncio.set_event_loop(self.loop)
        self.loop.run_forever()

    async def _accept(self, client_reader, client_writer) -> None:
        """在允许状态下转发本次客户端双向流量，并统一关闭双方连接。

        Args:
            client_reader: 当前接入测试客户端的异步字节读取流。
            client_writer: 当前接入测试客户端的异步字节写入流。
        """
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

    @staticmethod
    async def _copy(reader, writer) -> None:
        """转发一个方向的字节流，读到结束后关闭对应输出连接。

        Args:
            reader: 读取当前连接字节流的异步 StreamReader。
            writer: 发送当前连接字节流并负责关闭连接的异步 StreamWriter。
        """
        while packet := await reader.read(65536):
            writer.write(packet)
            await writer.drain()
        writer.close()

    def start(self) -> None:
        """启动代理线程并有界等待回环监听创建完成。"""
        self.thread.start()
        async def listen():
            """在代理事件循环内创建回环 TCP 监听。"""
            self.server = await asyncio.start_server(self._accept, "127.0.0.1", self.listen_port)
        asyncio.run_coroutine_threadsafe(listen(), self.loop).result(timeout=5)

    def disconnect(self) -> None:
        """禁止后续连接并在代理循环内关闭已登记连接，模拟仅客户端链路故障。"""
        self.allowed = False
        async def disconnect_clients():
            """关闭当前登记 socket 的快照，避免遍历期间集合变化。"""
            for writer in tuple(self.writers):
                writer.close()
        # 所有连接操作回到代理自己的事件循环，主线程仅有界等待完成。
        asyncio.run_coroutine_threadsafe(disconnect_clients(), self.loop).result(timeout=5)

    def reconnect(self) -> None:
        """恢复接收连接，由真实客户端自己的重连机制恢复业务。"""
        self.allowed = True

    def close(self) -> None:
        """幂等关闭监听、连接与后台任务，并有界等待线程终止。

        Raises:
            RuntimeError: 已关闭自有资源后，代理线程仍未在五秒内停止。
        """
        if self.closed:
            return
        self.closed = True
        async def stop():
            """在代理循环内关闭全部自有资源，并等待取消的后台任务结束。"""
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
