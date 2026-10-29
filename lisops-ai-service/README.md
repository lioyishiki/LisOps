# lisops-ai-service

Python 3.12 的 LangGraph/gRPC 服务基础。当前只运行两个异步节点的合成工作流，返回明确标记 `SYNTHETIC_ONLY` 的传输校验结果，不调用模型、采集主机或执行运维动作。

依赖按平台分别锁定为 `requirements.windows.lock.txt` 和 `requirements.linux.lock.txt`，两个平台使用相同的 48 个包版本。用对应锁文件执行 `python -m pip install --require-hashes -r <锁文件>`，再执行 `python -m pip install --no-deps --no-build-isolation .`。Python 版本为 3.12.10，LangGraph 为 1.2.16。

锁文件目前覆盖运行与协议生成工具的完整环境；`pyproject.toml` 的直接运行依赖为 gRPC、Protobuf 和 LangGraph。锁定环境中的 FastAPI、Uvicorn 未用于当前运行端口，`grpcio-tools` 用于共享协议生成，不属于诊断请求执行链路。

运行配置和证书配置分别见 `config/runtime.env.example`、`config/transport.env.example`。实际地址、端口和证书文件由部署环境注入，模板不保存环境值。生产配置必须启用双向 TLS，并校验 control-plane 工作负载身份；明文传输只允许显式 `local` 或 `test` 配置及回环绑定。

`LISOPS_ENVIRONMENT` 是与 Java 服务共用的部署环境标识，用于启动日志和 RPC 日志，格式为 `[a-z][a-z0-9-]{0,31}`，未配置时为 `local`。它独立于控制传输和测试能力的 `LISOPS_AI_PROFILE`；使用 `test` 配置时，日志仍记录实际部署环境标识。

启动入口为 `python -m lisops_ai.runtime.server`，安装后的命令为 `lisops-ai-service`。gRPC 协议由 `contracts/proto/lisops/ai/v1/diagnosis.proto` 统一生成，生成物含协议指纹校验。运行端点提供 `/livez`、`/readyz` 和 `/metrics`；故障延迟和活动请求查询只存在于 `test` 配置。

手写代码位于 `src/lisops_ai`：`rpc` 负责 gRPC 服务、请求校验和协议事件转换，`workflows` 定义 LangGraph 合成工作流，`runtime` 管理进程启动、本机运行探测和遥测；`configuration.py` 负责部署与传输配置，`protocol_fingerprint.py` 校验共享协议生成物。`src/lisops/ai/v1` 保存共享协议生成代码，使用独立的协议命名空间。

服务在内存中最多保留 1,024 个本次进程的运行标识，并限制同时活动运行数为 32；达到容量时明确拒绝新请求。没有持久检查点或故障后续跑能力。

测试：在仓库根目录执行 `python -m unittest discover -s lisops-ai-service/tests -v`；协议再生成检查执行 `python scripts/generate-proto.py --check`，兼容正反例执行 `python scripts/check-proto-compatibility.py --self-test`。
