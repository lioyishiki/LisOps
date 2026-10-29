package io.lisops.controlplane.support;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.spring.MybatisSqlSessionFactoryBean;
import io.lisops.contracts.EntityId;
import io.lisops.controlplane.configuration.ControlPlaneMybatisConfiguration;
import io.lisops.foundation.persistence.PersistenceConfiguration;
import java.util.Arrays;
import javax.sql.DataSource;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.PreparedStatementSetter;

/** 隔离 PG 测试复用生产 UUID、XML 及拦截器配置，不启动完整应用或扫描其他业务组件。 */
public final class MybatisPersistenceTestSupport {
    /** 测试装配仅提供静态入口。 */
    private MybatisPersistenceTestSupport() {}

    /**
     * 夹具仍使用 Spring JDBC 建立明确数据库状态，仅将实体值对象投影为驱动支持的 bigint。
     * @param source 本测试拥有的隔离数据源
     * @return 保留原事务、异常翻译和参数绑定的官方 JDBC 模板
     */
    public static JdbcTemplate jdbc(DataSource source) {
        return new JdbcTemplate(source) {
            /**
             * 参数化夹具无需了解生产 EntityId 的内部表示。
             * @param arguments 原始夹具参数
             * @return Spring 官方参数设置器
             */
            @Override protected PreparedStatementSetter newArgPreparedStatementSetter(Object[] arguments) {
                if (arguments==null) return super.newArgPreparedStatementSetter(null);
                Object[] bound=Arrays.stream(arguments)
                        .map(argument->argument instanceof EntityId entity ? entity.value() : argument).toArray();
                return super.newArgPreparedStatementSetter(bound);
            }
        };
    }

    /**
     * 创建与当前隔离数据源共享 Spring 事务的真实 MyBatis-Plus 会话。
     *
     * @param source 本测试拥有的隔离数据源
     * @param mapperTypes 本测试实际使用的生产 Mapper 类型
     * @return 按生产配置解析 SQL 的事务感知会话
     * @throws Exception 生产 XML、映射类型或会话工厂初始化失败
     */
    public static SqlSessionTemplate sqlSession(DataSource source, Class<?>... mapperTypes) throws Exception {
        var configuration=new MybatisConfiguration();
        configuration.setMapUnderscoreToCamelCase(true);
        new ControlPlaneMybatisConfiguration().uuidTypeHandler().customize(configuration);
        for (Class<?> mapper:mapperTypes) configuration.addMapper(mapper);
        var factory=new MybatisSqlSessionFactoryBean();
        factory.setDataSource(source);
        factory.setConfiguration(configuration);
        factory.setMapperLocations(new PathMatchingResourcePatternResolver().getResources("classpath*:/mapper/**/*.xml"));
        factory.setPlugins(new PersistenceConfiguration().mybatisPlusInterceptor());
        return new SqlSessionTemplate(factory.getObject());
    }
}
