package io.lisops.controlplane.infrastructure.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.protobuf.DescriptorProtos;
import io.lisops.contracts.ai.v1.Diagnosis;
import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/** 启动时验证打包 protobuf 描述符与生成锁清单一致，阻止协议生成产物漂移。 */
public final class ProtocolFingerprint {
    private static final String SOURCE_SHA256 = verifyAndLoad();

    /** 禁止实例化协议指纹工具，校验结果在类初始化时确定。 */
    private ProtocolFingerprint() {}

    /**
     * 返回通过描述符校验后加载的协议源摘要。
     *
     * @return 已与打包描述符核对后的协议源 SHA-256 十六进制摘要
     */
    public static String sourceSha256() {
        return SOURCE_SHA256;
    }

    /**
     * 读取生成锁清单，规范描述符后核对摘要，缺失或不一致时停止使用协议。
     *
     * @return 描述符摘要与生成锁一致时读取的协议源摘要
     * @throws IllegalStateException 生成锁清单缺失、描述符摘要不匹配或摘要校验失败
     */
    private static String verifyAndLoad() {
        try (var manifest = ProtocolFingerprint.class.getResourceAsStream("/META-INF/lisops/proto/generation.lock.json")) {
            if (manifest == null) {
                throw new IllegalStateException("Shared protobuf generation manifest missing");
            }
            var contract = new ObjectMapper().readTree(manifest);
            var canonical = Diagnosis.getDescriptor().toProto().toBuilder();
            canonical.getMessageTypeBuilderList().forEach(ProtocolFingerprint::clearImplicitJsonNames);
            byte[] descriptor = canonical.build().toByteArray();
            String fingerprint = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(descriptor));
            if (!fingerprint.equals(contract.get("descriptorSha256").asText())) {
                throw new IllegalStateException("Shared protobuf descriptor fingerprint mismatch");
            }
            return contract.get("sourceSha256").asText();
        } catch (IOException | NoSuchAlgorithmException exception) {
            throw new IllegalStateException("Shared protobuf manifest validation failed", exception);
        }
    }

    /**
     * 递归移除工具隐式生成的 JSON 名称，保持跨生成器指纹可比较。
     *
     * @param message 需要递归规范化隐式 JSON 字段名的 protobuf 描述构建器
     */
    private static void clearImplicitJsonNames(DescriptorProtos.DescriptorProto.Builder message) {
        message.getFieldBuilderList().forEach(DescriptorProtos.FieldDescriptorProto.Builder::clearJsonName);
        message.getNestedTypeBuilderList().forEach(ProtocolFingerprint::clearImplicitJsonNames);
    }
}
