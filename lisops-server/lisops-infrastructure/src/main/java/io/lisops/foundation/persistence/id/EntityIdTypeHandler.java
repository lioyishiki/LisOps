package io.lisops.foundation.persistence.id;

import io.lisops.contracts.EntityId;
import java.sql.CallableStatement;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import org.apache.ibatis.type.BaseTypeHandler;
import org.apache.ibatis.type.JdbcType;
import org.apache.ibatis.type.MappedJdbcTypes;
import org.apache.ibatis.type.MappedTypes;

/** 通过 MyBatis 官方扩展点以 BIGINT 绑定实体身份，避免隐式转换和精度丢失。 */
@MappedTypes(EntityId.class)
@MappedJdbcTypes(value = JdbcType.BIGINT, includeNullJdbcType = true)
public final class EntityIdTypeHandler extends BaseTypeHandler<EntityId> {
    /**
     * 为参数化语句写入完整 64 位整数，不拼接身份到 SQL。
     *
     * @param statement 当前预编译语句
     * @param index 参数下标
     * @param value 已验证的非空实体身份
     * @param jdbcType 当前映射声明的 JDBC 类型
     * @throws SQLException 数据库参数绑定失败
     */
    @Override public void setNonNullParameter(PreparedStatement statement, int index, EntityId value, JdbcType jdbcType) throws SQLException {
        statement.setLong(index, value.value());
    }

    /**
     * 按列名读取可空实体外键，保持 SQL NULL。
     *
     * @param result 当前查询结果
     * @param column 列名
     * @return 数据库非空身份；SQL NULL 时为 null
     * @throws SQLException 数据库读取失败
     */
    @Override public EntityId getNullableResult(ResultSet result, String column) throws SQLException {
        long value = result.getLong(column);
        return result.wasNull() ? null : new EntityId(value);
    }

    /**
     * 按列序读取可空实体外键，保持 SQL NULL。
     *
     * @param result 当前查询结果
     * @param column 列序
     * @return 数据库非空身份；SQL NULL 时为 null
     * @throws SQLException 数据库读取失败
     */
    @Override public EntityId getNullableResult(ResultSet result, int column) throws SQLException {
        long value = result.getLong(column);
        return result.wasNull() ? null : new EntityId(value);
    }

    /**
     * 从数据库函数输出读取可空实体身份。
     *
     * @param statement 当前函数调用
     * @param column 输出参数下标
     * @return 数据库非空身份；SQL NULL 时为 null
     * @throws SQLException 数据库读取失败
     */
    @Override public EntityId getNullableResult(CallableStatement statement, int column) throws SQLException {
        long value = statement.getLong(column);
        return statement.wasNull() ? null : new EntityId(value);
    }
}
