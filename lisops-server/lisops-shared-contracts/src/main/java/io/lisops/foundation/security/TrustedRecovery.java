package io.lisops.foundation.security;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.lisops.foundation.http.ApiException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/** 只信任外部 Ed25519 签名恢复记录，并核对当前清单与独立账本的一致性。 */
@Component
@ConditionalOnExpression("'${lisops.role}' == 'control-plane' or '${lisops.role}' == 'api-gateway'")
public class TrustedRecovery {
    private final BrowserSecurityProperties properties;
    private final PublicKey publicKey;
    private final ObjectMapper json = new ObjectMapper(JsonFactory.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build());

    /**
     * 从配置导入指定 Ed25519 公钥；公钥格式错误直接阻止启动。
     *
     * @param properties 精确来源、Cookie 策略及外部可信恢复配置
     * @throws IllegalArgumentException 外部 Ed25519 公钥不能解码或导入
     */
    public TrustedRecovery(BrowserSecurityProperties properties) {
        this.properties = properties;
        try {
            publicKey = KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(
                    Base64.getDecoder().decode(properties.recoveryPublicKey())));
        } catch (GeneralSecurityException | IllegalArgumentException invalid) {
            throw new IllegalArgumentException("trusted recovery public key invalid");
        }
    }

    /**
     * 经过外部签名和账本一致性验证的当前恢复世代及修订号。
     *
     * @param generation 当前可信恢复世代的规范 URL 安全编码
     * @param revision 文档修订号或可信恢复账本修订序号
     */
    public record Current(String generation, long revision) {}
    /**
     * 包含已验证清单和当前文件摘要的恢复快照，供恢复流程检查业务闸门及证明。
     *
     * @param current 已核对外部签名及独立账本的当前恢复身份
     * @param manifest 已经验证签名的当前恢复清单 JSON
     * @param currentSha256 当前恢复清单原始签名信封的 SHA-256 摘要
     */
    public record Snapshot(Current current, JsonNode manifest, String currentSha256) {}

    /**
     * 取得已验证且业务闸门开放的恢复世代；隔离状态不能授权业务。
     *
     * @return 已完成签名及账本核对且 businessOpen 为 true 的当前恢复身份
     * @throws ApiException 当前可信清单未开放业务，或签名和账本验证失败
     */
    public Current current() {
        Snapshot snapshot = snapshot();
        if (!snapshot.manifest().path("businessOpen").booleanValue()) throw unavailable();
        return snapshot.current();
    }

    /**
     * 读取完整验证快照，文件、签名或格式异常统一保持业务隔离。
     *
     * @return 包含可信恢复身份、签名清单及原始信封摘要的已验证快照
     * @throws ApiException 清单文件、签名、编码、世代或账本一致性校验失败
     */
    public Snapshot snapshot() {
        try { return verifiedCurrent(); }
        catch (IOException | GeneralSecurityException | IllegalArgumentException invalid) { throw unavailable(); }
    }

    /**
     * 逐次重读并核对当前清单和账本的世代、修订、清单标识及正文摘要。
     *
     * @return 当前清单和独立账本的世代、修订及摘要全部一致的恢复快照
     * @throws IOException 网络、请求正文或受控资源读取失败
     * @throws GeneralSecurityException Ed25519 签名验证所需算法、密钥或验证操作失败
     * @throws ApiException 当前清单和独立账本的身份、修订、摘要或闸门字段不一致
     */
    private Snapshot verifiedCurrent() throws IOException, GeneralSecurityException {
        byte[] currentBytes = read("current.json");
        JsonNode current = verifiedPayload(currentBytes);
        JsonNode ledger = verifiedPayload(read("ledger.json"));
        String generation = requiredText(current, "recoveryGeneration");
        long revision = current.path("revision").asLong(-1);
        UUID.fromString(requiredText(current, "manifestId"));
        byte[] generationBytes = Base64.getUrlDecoder().decode(generation);
        if (generationBytes.length != 32 || !generation.equals(Base64.getUrlEncoder().withoutPadding().encodeToString(generationBytes)) || revision < 1
                || revision != ledger.path("revision").asLong(-1)
                || !generation.equals(requiredText(ledger, "recoveryGeneration"))
                || !requiredText(current, "manifestId").equals(requiredText(ledger, "manifestId"))
                || !SecuritySecrets.equal(SecuritySecrets.sha256(currentBytes), requiredText(ledger, "currentSha256"))
                || !current.path("businessOpen").isBoolean()) throw unavailable();
        return new Snapshot(new Current(generation, revision), current, SecuritySecrets.sha256(currentBytes));
    }

    /**
     * 验证签名字节和签名密钥标识，再解析受信清单版本。
     *
     * @param envelopeBytes 待验证的签名信封原始字节
     * @return 签名、schemaVersion 和 signingKeyId 均通过校验的载荷 JSON
     * @throws IOException 网络、请求正文或受控资源读取失败
     * @throws GeneralSecurityException Ed25519 签名验证所需算法、密钥或验证操作失败
     * @throws ApiException 签名不可信、清单版本不支持或签名密钥标识不匹配
     */
    private JsonNode verifiedPayload(byte[] envelopeBytes) throws IOException, GeneralSecurityException {
        JsonNode envelope = json.readTree(envelopeBytes);
        byte[] payload = Base64.getUrlDecoder().decode(requiredText(envelope, "payload"));
        byte[] signature = Base64.getUrlDecoder().decode(requiredText(envelope, "signature"));
        Signature verifier = Signature.getInstance("Ed25519");
        verifier.initVerify(publicKey);
        verifier.update(payload);
        if (!verifier.verify(signature)) throw unavailable();
        JsonNode decoded = json.readTree(payload);
        if (decoded.path("schemaVersion").asInt(-1) != 1
                || !properties.recoveryKeyId().equals(requiredText(decoded, "signingKeyId"))) throw unavailable();
        return decoded;
    }

    /**
     * 只读取恢复目录中的普通非符号链接文件，并限制单文件大小。
     *
     * @param filename 可信恢复目录下的受控文件名
     * @return 可信目录中普通非符号链接文件的原始内容，单文件不超过一 MiB
     * @throws IOException 网络、请求正文或受控资源读取失败
     * @throws ApiException 目标不是普通非符号链接文件或超过一 MiB 限制
     */
    private byte[] read(String filename) throws IOException {
        Path file = properties.recoveryDirectory().resolve(filename);
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) > 1048576) throw unavailable();
        return Files.readAllBytes(file);
    }

    /**
     * 要求受信记录中的指定字段为非空文本，避免缺省值授权。
     *
     * @param document 已经由当前契约规定结构的 JSON 内容
     * @param key 受信恢复记录中必须存在的非空文本字段名
     * @return 受信 JSON 中存在、为文本且非空白的字段原值
     * @throws ApiException 受信记录中的指定字段缺失、不是文本或为空白
     */
    private static String requiredText(JsonNode document, String key) {
        JsonNode field = document.get(key);
        if (field == null || !field.isTextual() || field.textValue().isBlank()) throw unavailable();
        return field.textValue();
    }

    /**
     * 生成统一恢复隔离错误，阻止不可信或不完整恢复状态继续提供受权业务。
     *
     * @return 固定 RECOVERY_ISOLATED 服务隔离异常，尚未抛出
     */
    private static ApiException unavailable() {
        return new ApiException("RECOVERY_ISOLATED", "受权业务当前处于隔离状态", HttpStatus.SERVICE_UNAVAILABLE);
    }
}
