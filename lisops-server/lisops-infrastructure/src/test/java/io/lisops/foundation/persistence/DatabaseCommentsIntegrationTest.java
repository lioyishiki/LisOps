package io.lisops.foundation.persistence;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;

/** 验证最新数据库对象的中文备注、备注迁移幂等与未来正常分区继承。 */
class DatabaseCommentsIntegrationTest {
    private String schema;

    /** 创建独立随机 schema 并执行所有正式迁移。 */
    @BeforeEach void installLatestSchema() {
        schema="comments_"+UUID.randomUUID().toString().replace("-","");
        migration().migrate();
    }

    /**
     * 仅清理本例拥有的随机 schema。
     * @throws SQLException 测试 schema 清理失败
     */
    @AfterEach void removeSchema() throws SQLException {
        if(schema!=null)execute("DROP SCHEMA "+schema+" CASCADE");
    }

    /**
     * 对所有当前表列检查中文，并验证重建今日分区与重复迁移不丢失说明。
     * @throws Exception 数据库查询或迁移资源读取失败
     */
    @Test void chineseCommentsCoverCurrentAndFuturePartitionsAndRemainIdempotent() throws Exception {
        assertChineseCoverage();
        assertThat(query("SELECT count(*)::text FROM pg_class WHERE relnamespace=current_schema()::regnamespace"
                +" AND relkind IN ('i','I') AND coalesce(obj_description(oid,'pg_class'),'') !~ '[一-鿿]'"))
                .containsExactly("0");
        assertThat(query("SELECT count(*)::text FROM pg_proc WHERE pronamespace=current_schema()::regnamespace"
                +" AND coalesce(obj_description(oid,'pg_proc'),'') !~ '[一-鿿]'"))
                .containsExactly("0");
        assertThat(migration().migrate().migrationsExecuted).isZero();
        List<String> constraints=constraints();
        execute(new ClassPathResource("db/migration/V10__database_chinese_comments.sql")
                .getContentAsString(StandardCharsets.UTF_8));
        assertThat(constraints()).isEqualTo(constraints);
        assertChineseCoverage();
        String today=query("SELECT 'metric_receipts_'||to_char((clock_timestamp() AT TIME ZONE 'UTC')::date,'YYYYMMDD')").getFirst();
        execute("DROP TABLE "+today);
        execute("SELECT ensure_metric_receipt_partition((clock_timestamp() AT TIME ZONE 'UTC')::date)");
        assertChineseCoverage();
        execute("COMMENT ON TABLE "+today+" IS NULL; COMMENT ON COLUMN "+today+".point_key IS NULL");
        execute("SELECT ensure_metric_receipt_partition((clock_timestamp() AT TIME ZONE 'UTC')::date)");
        assertChineseCoverage();
        assertThat(query("SELECT schema_version FROM foundation_schema_metadata")).containsExactly("9");
        assertThat(query("SELECT count(*)::text FROM pg_constraint WHERE connamespace=current_schema()::regnamespace AND contype='f'"))
                .containsExactly("0");
    }

    /**
     * 当前 schema、所有普通或分区表及每个用户列均必须具备中文说明。
     * @throws SQLException 数据库备注查询失败
     */
    private void assertChineseCoverage() throws SQLException {
        assertThat(query("SELECT current_schema() WHERE coalesce(obj_description(current_schema()::regnamespace,'pg_namespace'),'') !~ '[一-鿿]'"))
                .isEmpty();
        assertThat(query("SELECT relname FROM pg_class WHERE relnamespace=current_schema()::regnamespace AND relkind IN ('r','p')"
                +" AND coalesce(obj_description(oid,'pg_class'),'') !~ '[一-鿿]'"))
                .isEmpty();
        assertThat(query("SELECT relation.relname||'.'||attribute.attname FROM pg_class relation"
                +" JOIN pg_attribute attribute ON attribute.attrelid=relation.oid AND attribute.attnum>0 AND NOT attribute.attisdropped"
                +" WHERE relation.relnamespace=current_schema()::regnamespace AND relation.relkind IN ('r','p')"
                +" AND coalesce(col_description(relation.oid,attribute.attnum),'') !~ '[一-鿿]'"))
                .isEmpty();
    }

    /**
     * 读取固定排序的约束定义，证明再次执行备注不改变数据完整性约束。
     * @return 表名、约束名及定义的稳定清单
     * @throws SQLException 约束元数据读取失败
     */
    private List<String> constraints() throws SQLException {
        return query("SELECT conrelid::regclass::text||':'||conname||':'||pg_get_constraintdef(oid) FROM pg_constraint"
                +" WHERE connamespace=current_schema()::regnamespace ORDER BY conrelid::regclass::text,conname");
    }

    /**
     * 创建限定在当前随机 schema 的正式 Flyway 实例。
     * @return 执行最新迁移的 Flyway
     */
    private Flyway migration() {
        return Flyway.configure().dataSource(required("LISOPS_TEST_DB_URL"),required("LISOPS_TEST_DB_MIGRATION_USERNAME"),
                required("LISOPS_TEST_DB_MIGRATION_PASSWORD")).schemas(schema).defaultSchema(schema).load();
    }

    /**
     * 以迁移账号连接当前 schema，调用者关闭连接。
     * @return 已选择测试 schema 的连接
     * @throws SQLException 连接或 schema 选择失败
     */
    private Connection connection() throws SQLException {
        Connection connection=DriverManager.getConnection(required("LISOPS_TEST_DB_URL"),required("LISOPS_TEST_DB_MIGRATION_USERNAME"),
                required("LISOPS_TEST_DB_MIGRATION_PASSWORD"));
        connection.setSchema(schema);
        return connection;
    }

    /**
     * 执行源码中固定的测试 SQL，生命周期限定在当前调用。
     * @param sql 固定测试语句
     * @throws SQLException SQL 执行失败
     */
    private void execute(String sql) throws SQLException {
        try(Connection connection=connection();var statement=connection.createStatement()){statement.execute(sql);}
    }

    /**
     * 读取单列查询结果，保留数据库排序。
     * @param sql 固定单列查询
     * @return 查询文本结果清单
     * @throws SQLException SQL 执行或结果读取失败
     */
    private List<String> query(String sql) throws SQLException {
        try(Connection connection=connection();var statement=connection.createStatement();var rows=statement.executeQuery(sql)) {
            List<String> entries=new ArrayList<>();
            while(rows.next())entries.add(rows.getString(1));
            return entries;
        }
    }

    /**
     * 读取必需集成环境，缺失时明确失败且不回显秘密。
     * @param name 环境变量名
     * @return 非空环境配置
     * @throws IllegalStateException 配置缺失
     */
    private static String required(String name) {
        String configured=System.getenv(name);
        if(configured==null||configured.isBlank())throw new IllegalStateException("Required integration environment: "+name);
        return configured;
    }
}
