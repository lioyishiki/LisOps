package io.lisops.foundation.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;

/** 验证 bigint 雪花键、逻辑引用索引、基础约束与拒绝非空库的事务原子性。 */
class SnowflakeSchemaIntegrationTest {
    private String schema;

    /** 为每例创建独立 V8 schema，保留正式安装种子。 */
    @BeforeEach void installVersionEight() {
        schema="snowflake_"+UUID.randomUUID().toString().replace("-","");
        migration("8").migrate();
    }

    /**
     * 仅删除本例创建的随机 schema。
     * @throws SQLException 清理测试 schema 失败
     */
    @AfterEach void removeSchema() throws SQLException {
        if(schema==null)return;
        execute("DROP SCHEMA "+schema+" CASCADE");
    }

    /**
     * 验证二十类新实体可写入，物理 FK 全部移除，逻辑关系索引与不可变约束继续生效。
     * @throws Exception 数据库验证或测试资源读取失败
     */
    @Test void freshSchemaUsesExplicitSnowflakeKeysAndKeepsOriginalConstraints() throws Exception {
        assertThat(foreignKeys()).hasSize(58);
        List<String> logicalRelations=logicalRelations();
        migration("9").migrate();
        assertThat(foreignKeys()).isEmpty();
        assertThat(query("SELECT count(*)::text FROM pg_constraint WHERE connamespace=current_schema()::regnamespace AND contype='f'"))
                .containsExactly("0");
        List<String> indexes=relationshipIndexes();
        for(String relation:logicalRelations)assertThat(indexes.stream().anyMatch(index->index.equals(relation)||index.startsWith(relation+",")))
                .as("logical relationship index %s",relation).isTrue();
        assertThat(query("SELECT count(*)::text FROM information_schema.columns WHERE table_schema=current_schema()"
                +" AND column_name='id' AND data_type='bigint'")).containsExactly("20");
        assertThat(query("SELECT count(*)::text FROM information_schema.columns WHERE table_schema=current_schema()"
                +" AND column_name='id' AND (column_default IS NOT NULL OR is_identity<>'NO')")).containsExactly("0");
        assertThat(query("SELECT count(*)::text FROM iam_roles WHERE id::bigint>9007199254740991 AND ((id::bigint>>12)&1023)=1023"))
                .containsExactly("3");
        assertThat(query("SELECT count(*)::text FROM iam_role_actions")).containsExactly("34");
        assertThat(query("SELECT count(*)::text FROM information_schema.columns WHERE table_schema=current_schema()"
                +" AND ((table_name='iam_sessions' AND column_name='session_id') OR"
                +" (table_name='evidence_request_history' AND column_name='correlation_id')) AND data_type='uuid'"))
                .containsExactly("2");
        execute(new ClassPathResource("db/snowflake/v9-entities.sql").getContentAsString(java.nio.charset.StandardCharsets.UTF_8));
        assertRejected("INSERT INTO foundation_records(label) VALUES('missing-id')","23502");
        for(String invalid:List.of("0","-1")) {
            assertRejected("INSERT INTO foundation_records(id,label) VALUES('"+invalid+"','invalid')","23514");
        }
        assertRejected("INSERT INTO foundation_records(id,label) VALUES('9223372036854775808','overflow')","22003");
        execute("INSERT INTO foundation_records(id,label) VALUES('9223372036854775807','largest-id')");
        assertThat(query("SELECT id FROM foundation_records WHERE label='largest-id'")).containsExactly("9223372036854775807");
        assertRejected("UPDATE registration_credentials SET status='ISSUED',consumed_at=NULL","23514");
        assertRejected("UPDATE metric_point_keys SET canonical_labels='changed'","23514");
        assertThat(query("SELECT to_regclass('legacy_entity_ids') IS NULL")).containsExactly("t");
    }

    /**
     * 未来创建的接收分区也不能重新生成物理 FK，旧维护函数仍只清理有限空分区。
     * @throws SQLException 分区维护或约束查询失败
     */
    @Test void futurePartitionsKeepLogicalRelationships() throws SQLException {
        migration("9").migrate();
        String partition=query("SELECT 'metric_receipts_'||to_char((clock_timestamp() AT TIME ZONE 'UTC')::date,'YYYYMMDD')").getFirst();
        execute("DROP TABLE "+partition);
        execute("SELECT ensure_metric_receipt_partition((clock_timestamp() AT TIME ZONE 'UTC')::date)");
        assertThat(query("SELECT count(*)::text FROM pg_constraint WHERE connamespace=current_schema()::regnamespace AND contype='f'"))
                .containsExactly("0");
        int dropped=Integer.parseInt(query("SELECT drop_expired_metric_receipt_partitions()::text").getFirst());
        assertThat(dropped).isBetween(0,2);
    }

    /**
     * 拒绝已有业务记录且保留原行、原 UUID 类型和 Flyway 版本。
     * @throws SQLException 原 schema 查询或种子写入失败
     */
    @Test void occupiedSchemaIsRejectedWithoutChangingExistingData() throws SQLException {
        execute("INSERT INTO foundation_records(label) VALUES('retained')");
        List<String> originalColumns=columns();
        assertThatThrownBy(()->migration("9").migrate()).isInstanceOf(FlywayException.class)
                .hasStackTraceContaining("R09 requires a fresh schema").hasStackTraceContaining("new schema");
        assertThat(columns()).isEqualTo(originalColumns);
        assertThat(query("SELECT label FROM foundation_records")).containsExactly("retained");
        assertThat(query("SELECT version FROM flyway_schema_history WHERE success AND version IS NOT NULL ORDER BY installed_rank"))
                .containsExactly("1","2","3","4","5","6","7","8");
    }

    /**
     * 修改过的安装角色或版本种子不能被静默转换。
     * @throws SQLException 原安装角色写入或读取失败
     */
    @Test void customizedBuiltinSeedRequiresNewSchema() throws SQLException {
        execute("UPDATE iam_roles SET name='customized' WHERE code='ADMIN'");
        assertThatThrownBy(()->migration("9").migrate()).isInstanceOf(FlywayException.class)
                .hasStackTraceContaining("untouched installation seeds");
        assertThat(query("SELECT name FROM iam_roles WHERE code='ADMIN'")).containsExactly("customized");
        execute("UPDATE iam_roles SET name='管理员' WHERE code='ADMIN'; UPDATE foundation_schema_metadata SET schema_version='customized'");
        assertThatThrownBy(()->migration("9").migrate()).isInstanceOf(FlywayException.class)
                .hasStackTraceContaining("untouched installation seeds");
        assertThat(query("SELECT schema_version FROM foundation_schema_metadata")).containsExactly("customized");
    }

    /**
     * 在完整 DDL 之后注入失败，证明主键、外键及新增表仍由同一事务回滚。
     * @throws Exception 数据库连接或迁移资源读取失败
     */
    @Test void failureAfterConversionRollsBackEntireSchema() throws Exception {
        List<String> originalColumns=columns();
        List<String> originalKeys=foreignKeys();
        try(Connection connection=connection();var statement=connection.createStatement()) {
            connection.setAutoCommit(false);
            statement.execute(new ClassPathResource("db/migration/V9__snowflake_entity_primary_keys.sql")
                    .getContentAsString(java.nio.charset.StandardCharsets.UTF_8));
            assertThatThrownBy(()->statement.execute("SELECT 1/0")).isInstanceOf(SQLException.class);
            connection.rollback();
        }
        assertThat(columns()).isEqualTo(originalColumns);
        assertThat(foreignKeys()).isEqualTo(originalKeys);
        assertThat(query("SELECT to_regclass('cosid_machine') IS NULL")).containsExactly("t");
    }

    /**
     * 创建仅使用正式迁移资源、限定目标版本的 Flyway。
     * @param target 需要达到的正式迁移版本
     * @return 使用独立 schema 的版本限定迁移器
     */
    private Flyway migration(String target) {
        return Flyway.configure().dataSource(required("LISOPS_TEST_DB_URL"),required("LISOPS_TEST_DB_MIGRATION_USERNAME"),
                required("LISOPS_TEST_DB_MIGRATION_PASSWORD")).schemas(schema).defaultSchema(schema).target(target).load();
    }

    /**
     * 读取声明 FK，排除 PostgreSQL 自动复制到分区上的物理约束。
     * @return 按表名和约束名排序的外键定义
     * @throws SQLException 数据库元数据查询失败
     */
    private List<String> foreignKeys() throws SQLException {
        return query("SELECT relation.relname||':'||link.conname||':'||pg_get_constraintdef(link.oid) FROM pg_constraint link"
                +" JOIN pg_class relation ON relation.oid=link.conrelid JOIN pg_namespace namespace ON namespace.oid=relation.relnamespace"
                +" WHERE namespace.nspname=current_schema() AND link.contype='f' AND relation.relname NOT LIKE 'metric_receipts_%' ORDER BY 1");
    }

    /**
     * 在 V8 中读取实体关系组成列，后续只要求逻辑索引。
     * @return 原声明关系的表和列前缀
     * @throws SQLException 数据库元数据查询失败
     */
    private List<String> logicalRelations() throws SQLException {
        return query("SELECT relation.relname||':'||array_to_string(ARRAY(SELECT attribute.attname FROM unnest(link.conkey) WITH ORDINALITY"
                +" key_column(attnum,position) JOIN pg_attribute attribute ON attribute.attrelid=link.conrelid AND attribute.attnum=key_column.attnum"
                +" ORDER BY key_column.position),',') FROM pg_constraint link JOIN pg_class relation ON relation.oid=link.conrelid"
                +" WHERE link.connamespace=current_schema()::regnamespace AND link.contype='f' AND relation.relname NOT LIKE 'metric_receipts_%'");
    }

    /**
     * 读取完整有效 B-tree 的列顺序，避免把部分或表达式索引误当作逻辑关系支持。
     * @return 有完整覆盖能力的表和索引列前缀
     * @throws SQLException 数据库元数据查询失败
     */
    private List<String> relationshipIndexes() throws SQLException {
        return query("SELECT relation.relname||':'||array_to_string(ARRAY(SELECT attribute.attname FROM unnest(registered_index.indkey::smallint[])"
                +" WITH ORDINALITY index_column(attnum,position) JOIN pg_attribute attribute ON attribute.attrelid=relation.oid"
                +" AND attribute.attnum=index_column.attnum WHERE index_column.position<=registered_index.indnkeyatts ORDER BY index_column.position),',') FROM pg_index registered_index"
                +" JOIN pg_class relation ON relation.oid=registered_index.indrelid JOIN pg_class index_relation ON index_relation.oid=registered_index.indexrelid"
                +" JOIN pg_am index_method ON index_method.oid=index_relation.relam WHERE relation.relnamespace=current_schema()::regnamespace"
                +" AND registered_index.indisvalid AND registered_index.indisready AND registered_index.indpred IS NULL"
                +" AND registered_index.indexprs IS NULL AND index_method.amname='btree'");
    }

    /**
     * 读取可稳定比较的列结构，验证失败时无部分 DDL 留下。
     * @return 按表和列序号排序的结构描述
     * @throws SQLException 数据库元数据查询失败
     */
    private List<String> columns() throws SQLException {
        return query("SELECT table_name||':'||column_name||':'||data_type||':'||coalesce(character_maximum_length::text,'')||':'||is_nullable||':'||coalesce(column_default,'')||':'||is_identity"
                +" FROM information_schema.columns WHERE table_schema=current_schema() ORDER BY table_name,ordinal_position");
    }

    /**
     * 以独立连接执行固定测试 SQL，错误直接传播。
     * @param sql 测试源码中的固定 SQL
     * @throws SQLException SQL 执行失败
     */
    private void execute(String sql) throws SQLException {
        try(Connection connection=connection();var statement=connection.createStatement()){statement.execute(sql);}
    }

    /**
     * 返回单列查询的有序文本结果，连接生命周期限定在当前调用。
     * @param sql 测试源码中的固定单列查询
     * @return 结果集顺序对应的文本清单
     * @throws SQLException SQL 执行或读取失败
     */
    private List<String> query(String sql) throws SQLException {
        try(Connection connection=connection();var statement=connection.createStatement();var rows=statement.executeQuery(sql)) {
            List<String> entries=new ArrayList<>();
            while(rows.next())entries.add(rows.getString(1));
            return entries;
        }
    }

    /**
     * 固定检查 PostgreSQL SQLSTATE，避免把其他数据库故障误当成约束生效。
     * @param sql 预期由约束拒绝的固定语句
     * @param state 预期 PostgreSQL SQLSTATE
     */
    private void assertRejected(String sql,String state) {
        assertThatThrownBy(()->execute(sql)).isInstanceOf(SQLException.class)
                .extracting(failure->((SQLException)failure).getSQLState()).isEqualTo(state);
    }

    /**
     * 使用迁移账号连接当前随机 schema；秘密仅来自环境变量。
     * @return 调用者负责关闭的数据库连接
     * @throws SQLException 数据库连接或 schema 选择失败
     */
    private Connection connection() throws SQLException {
        Connection connection=DriverManager.getConnection(required("LISOPS_TEST_DB_URL"),required("LISOPS_TEST_DB_MIGRATION_USERNAME"),
                required("LISOPS_TEST_DB_MIGRATION_PASSWORD"));
        connection.setSchema(schema);
        return connection;
    }

    /**
     * 缺失必需集成环境时显式失败，不回显凭据内容。
     * @param name 必需集成配置的环境变量名
     * @return 环境变量中的非空配置
     * @throws IllegalStateException 配置未提供
     */
    private static String required(String name) {
        String configured=System.getenv(name);
        if(configured==null||configured.isBlank())throw new IllegalStateException("Required integration environment: "+name);
        return configured;
    }
}
