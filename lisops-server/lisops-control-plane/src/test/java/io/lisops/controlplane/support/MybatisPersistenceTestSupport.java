package io.lisops.controlplane.support;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.spring.MybatisSqlSessionFactoryBean;
import io.lisops.controlplane.configuration.ControlPlaneMybatisConfiguration;
import io.lisops.foundation.persistence.PersistenceConfiguration;
import javax.sql.DataSource;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;

/** 隔离 PG 测试复用生产 UUID、XML 及拦截器配置，不启动完整应用或扫描其他业务组件。 */
public final class MybatisPersistenceTestSupport {
    /** 测试装配仅提供静态入口。 */
    private MybatisPersistenceTestSupport() {}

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
