package io.lisops.foundation.http;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.SerializerProvider;
import com.fasterxml.jackson.databind.deser.std.StdDeserializer;
import com.fasterxml.jackson.databind.module.SimpleModule;
import com.fasterxml.jackson.databind.ser.std.StdSerializer;
import io.lisops.contracts.EntityId;
import java.io.IOException;

/** 将实体身份映射为严格 JSON 字符串，数值计数和版本字段保持原合同。 */
public final class EntityIdJsonModule extends SimpleModule {
    /** 注册实体值类型的标准 Jackson 扩展，不修改普通 Long 的读写行为。 */
    public EntityIdJsonModule() {
        super("lisops-entity-id");
        addSerializer(EntityId.class, new EntityIdSerializer());
        addDeserializer(EntityId.class, new EntityIdDeserializer());
    }

    /** 输出十进制字符串，浏览器不能把主键误读为浮点数。 */
    private static final class EntityIdSerializer extends StdSerializer<EntityId> {
        /** 绑定唯一实体值类型。 */
        private EntityIdSerializer() { super(EntityId.class); }

        /**
         * 输出已验证身份的精确十进制表示。
         *
         * @param value 非空实体身份
         * @param output 当前 JSON 输出流
         * @param provider Jackson 序列化上下文
         * @throws IOException 输出流不可写
         */
        @Override public void serialize(EntityId value, JsonGenerator output, SerializerProvider provider) throws IOException {
            output.writeString(value.toString());
        }
    }

    /** 阻止 Jackson 默认标量强转把数值或布尔值当作 ID 字符串。 */
    private static final class EntityIdDeserializer extends StdDeserializer<EntityId> {
        /** 绑定唯一实体值类型。 */
        private EntityIdDeserializer() { super(EntityId.class); }

        /**
         * 只接收规范十进制字符串，拒绝已经可能丢失精度的 JSON 数值。
         *
         * @param input 当前 JSON 输入流
         * @param context Jackson 反序列化上下文
         * @return 已验证的精确实体身份
         * @throws IOException 解析失败或当前字段不是规范 ID 字符串
         */
        @Override public EntityId deserialize(JsonParser input, DeserializationContext context) throws IOException {
            if (!input.hasToken(JsonToken.VALUE_STRING)) {
                return context.reportInputMismatch(EntityId.class, "Entity ID must be a decimal JSON string");
            }
            try { return EntityId.parse(input.getText()); }
            catch (IllegalArgumentException failure) {
                return context.reportInputMismatch(EntityId.class, "Entity ID is outside canonical positive bigint text");
            }
        }
    }
}
