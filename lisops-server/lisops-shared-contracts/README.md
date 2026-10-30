# lisops-shared-contracts

跨语言协议的 Java 产物模块，没有独立启动入口。根据仓库根目录 `contracts/proto` 生成 protobuf 消息和 gRPC stub，打包 OpenAPI 及协议生成指纹；依赖仅用于这些协议产物。

本模块不承载 Spring 配置、数据库迁移、认证授权或基础设施客户端。Maven Enforcer 同时检查直接与传递依赖，阻止已列出的运行框架和基础设施依赖进入契约模块。协议源统一维护在 `contracts/`，不直接修改生成文件。

服务共同运行基础见 [lisops-common](../lisops-common/README.md)，运行角色的设施选择见[后端说明](../README.md)。
