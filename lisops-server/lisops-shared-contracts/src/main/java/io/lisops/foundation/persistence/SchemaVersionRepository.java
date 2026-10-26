package io.lisops.foundation.persistence;

import org.springframework.jdbc.core.JdbcTemplate;

/** 读取数据库业务元数据中的当前版本，避免把构建版本误当迁移状态。 */
public final class SchemaVersionRepository {
    private final JdbcTemplate jdbcTemplate;

    /**
     * 绑定运行账号的 JDBC 组件，版本查询不需要迁移权限。
     *
     * @param jdbcTemplate 以运行账号访问当前 schema 的 JDBC 组件
     */
    public SchemaVersionRepository(JdbcTemplate jdbcTemplate) { this.jdbcTemplate = jdbcTemplate; }

    /**
     * 查询唯一 schema 元数据记录，缺失或不可访问时让启动校验显式失败。
     *
     * @return 唯一元数据行保存的 schema 版本；记录缺失会抛出查询异常
     */
    public String currentVersion() {
        return jdbcTemplate.queryForObject("SELECT schema_version FROM foundation_schema_metadata WHERE singleton_id = 1", String.class);
    }
}
