package io.lisops.foundation.http;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.lisops.contracts.EntityId;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.format.support.DefaultFormattingConversionService;

/** 验证 bigint 全范围身份在 JSON、MVC 参数与 Java 值对象之间不丢失精度。 */
class EntityIdBoundaryTest {
    private final ObjectMapper json = new ObjectMapper().registerModule(new EntityIdJsonModule());

    /**
     * 验证超出 JavaScript 安全整数范围的身份仍逐位往返，普通版本字段维持数值。
     *
     * @throws Exception 序列化或反序列化身份边界 JSON 失败
     */
    @Test
    void preservesAllBigintDigitsWithoutChangingCounters() throws Exception {
        for (long value : new long[] {1, 9007199254740993L, Long.MAX_VALUE}) {
            var document = new Document(new EntityId(value), 2L);
            String encoded = json.writeValueAsString(document);
            assertEquals("{\"id\":\"" + value + "\",\"version\":2}", encoded);
            assertEquals(document, json.readValue(encoded, Document.class));
        }
        assertEquals("{\"id\":null,\"version\":2}", json.writeValueAsString(new Document(null, 2)));
    }

    /** 拒绝非规范文本和 Jackson 默认标量强转，避免边界先舍入再进入数据库。 */
    @Test
    void rejectsAmbiguousAndOverflowJsonIdentities() {
        for (String input : List.of("0", "-1", "1", "true", "[]", "{}", "1.0", "1e3",
                "\"0\"", "\"01\"", "\"+1\"", "\" 1\"", "\"1 \"", "\"1.0\"", "\"1e3\"",
                "\"9223372036854775808\"", "\"00000000-0000-0000-0000-000000000001\"")) {
            assertThrows(Exception.class, () -> json.readValue(input, EntityId.class), input);
        }
    }

    /** 在 MVC 路径和查询参数复用同一纯契约解析器。 */
    @Test
    void convertsMvcParametersWithSameStrictRules() {
        var conversions = new DefaultFormattingConversionService();
        new EntityIdWebConfiguration().addFormatters(conversions);
        assertEquals(new EntityId(Long.MAX_VALUE), conversions.convert(Long.toString(Long.MAX_VALUE), EntityId.class));
        for (String value : List.of("0", "01", "+1", " 1", "1.0", "9223372036854775808")) {
            assertThrows(org.springframework.core.convert.ConversionFailedException.class, () -> conversions.convert(value, EntityId.class), value);
        }
    }

    /** 验证值对象自身不接受数据库 bigint 范围以外或非正值。 */
    @Test
    void enforcesPositiveCanonicalValueSemantics() {
        assertThrows(IllegalArgumentException.class, () -> new EntityId(0));
        assertThrows(IllegalArgumentException.class, () -> new EntityId(-1));
        assertThrows(IllegalArgumentException.class, () -> EntityId.parse(null));
        assertTrue(new EntityId(1).compareTo(new EntityId(Long.MAX_VALUE)) < 0);
        assertEquals(new EntityId(42), EntityId.parse("42"));
    }

    /**
     * 承载身份和普通版本字段，用于验证定向序列化范围。
     *
     * @param id 需要按精确十进制字符串传输的实体身份，可为空
     * @param version 维持 JSON 数值语义的普通版本计数
     */
    record Document(EntityId id, long version) {}
}
