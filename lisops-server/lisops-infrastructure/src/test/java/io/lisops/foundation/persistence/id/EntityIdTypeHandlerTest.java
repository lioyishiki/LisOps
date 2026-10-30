package io.lisops.foundation.persistence.id;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import io.lisops.contracts.EntityId;
import java.sql.CallableStatement;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import org.apache.ibatis.type.JdbcType;
import org.junit.jupiter.api.Test;

/** 验证身份绑定使用 BIGINT 且可空关系不会被转换成零身份。 */
class EntityIdTypeHandlerTest {
    private final EntityIdTypeHandler handler = new EntityIdTypeHandler();

    /**
     * 写入 long 全范围值时不经过浮点数或字符串中转。
     *
     * @throws Exception 配置或调用 JDBC 参数绑定、可空读取替身失败
     */
    @Test
    void bindsExactLong() throws Exception {
        var statement = mock(PreparedStatement.class);
        handler.setNonNullParameter(statement, 3, new EntityId(Long.MAX_VALUE), JdbcType.BIGINT);
        verify(statement).setLong(3, Long.MAX_VALUE);
    }

    /**
     * SQL NULL 外键保持 null，非空结果保持最大 bigint 的每一位。
     *
     * @throws Exception 配置或调用 JDBC 参数绑定、可空读取替身失败
     */
    @Test
    void distinguishesSqlNullFromPositiveId() throws Exception {
        var result = mock(ResultSet.class);
        when(result.getLong("id")).thenReturn(Long.MAX_VALUE, 0L);
        when(result.wasNull()).thenReturn(false, true, false);
        assertEquals(new EntityId(Long.MAX_VALUE), handler.getNullableResult(result, "id"));
        assertNull(handler.getNullableResult(result, "id"));
        when(result.getLong(1)).thenReturn(42L);
        assertEquals(new EntityId(42), handler.getNullableResult(result, 1));
        var call = mock(CallableStatement.class);
        when(call.getLong(1)).thenReturn(42L);
        when(call.wasNull()).thenReturn(false, true);
        assertEquals(new EntityId(42), handler.getNullableResult(call, 1));
        when(call.getLong(1)).thenReturn(0L);
        assertNull(handler.getNullableResult(call, 1));
    }
}
