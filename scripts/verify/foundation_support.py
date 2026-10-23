"""Runtime-only fixture configuration and bounded connection fault injection."""
from __future__ import annotations

import asyncio
from dataclasses import dataclass
import json
from pathlib import Path
import threading


def private_environment(path: Path) -> dict[str, str]:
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
    directory: Path
    project: str
    environment_file: Path
    admin_database: str
    broker_username: str
    broker_vhost: str
    s3_access_key: str

    @classmethod
    def from_file(cls, path: Path) -> ExistingInfrastructure:
        configuration = json.loads(path.read_text(encoding="utf-8-sig"))
        return cls(Path(configuration["directory"]), configuration["project"],
                   Path(configuration["environmentFile"]), configuration["adminDatabase"],
                   configuration["brokerUsername"], configuration["brokerVhost"], configuration["s3AccessKey"])


class ConnectionFaultProxy:
    """Faults only a fixture client's sockets; the shared dependency keeps running."""
    def __init__(self, target_port: int, listen_port: int):
        self.target_port = target_port
        self.listen_port = listen_port
        self.allowed = True
        self.loop = asyncio.new_event_loop()
        self.server = None
        self.writers = set()
        self.closed = False
        self.thread = threading.Thread(target=self._serve, daemon=True)

    def _serve(self) -> None:
        asyncio.set_event_loop(self.loop)
        self.loop.run_forever()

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
            pass
        finally:
            for writer in (client_writer, upstream_writer):
                if writer is not None:
                    self.writers.discard(writer)
                    writer.close()

    @staticmethod
    async def _copy(reader, writer) -> None:
        while packet := await reader.read(65536):
            writer.write(packet)
            await writer.drain()
        writer.close()

    def start(self) -> None:
        self.thread.start()
        async def listen():
            self.server = await asyncio.start_server(self._accept, "127.0.0.1", self.listen_port)
        asyncio.run_coroutine_threadsafe(listen(), self.loop).result(timeout=5)

    def disconnect(self) -> None:
        self.allowed = False
        async def disconnect_clients():
            for writer in tuple(self.writers):
                writer.close()
        asyncio.run_coroutine_threadsafe(disconnect_clients(), self.loop).result(timeout=5)

    def reconnect(self) -> None:
        self.allowed = True

    def close(self) -> None:
        if self.closed:
            return
        self.closed = True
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
