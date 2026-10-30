package io.lisops.controlplane.hosts;

import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

/** 固定主机模块职责边界，阻止控制器或跨业务调用绕过服务合同。 */
@AnalyzeClasses(packages = "io.lisops.controlplane", importOptions = ImportOption.DoNotIncludeTests.class)
class HostArchitectureTest {
    /** HTTP 入口只能通过服务合同进入业务，不能直接绑定实现或仓储。 */
    @ArchTest
    static final ArchRule CONTROLLERS_USE_SERVICE_CONTRACTS = noClasses()
            .that().resideInAPackage("..hosts.controller..")
            .should().dependOnClassesThat().resideInAnyPackage("..hosts.service.impl..", "..hosts.repository..");

    /** service 包只承载调用方依赖的接口，具体事务实现位于独立子包。 */
    @ArchTest
    static final ArchRule SERVICE_CONTRACTS_ARE_INTERFACES = classes()
            .that().resideInAPackage("io.lisops.controlplane.hosts.service")
            .should().beInterfaces();

    /** 服务合同不能把实现、持久化或 Spring 装配细节暴露给调用方。 */
    @ArchTest
    static final ArchRule SERVICE_CONTRACTS_HIDE_IMPLEMENTATION = noClasses()
            .that().resideInAPackage("io.lisops.controlplane.hosts.service")
            .should().dependOnClassesThat().resideInAnyPackage(
                    "..hosts.service.impl..", "..hosts.repository..", "..hosts.controller..", "org.springframework..");

    /** 仓储只供本模块业务实现使用，跨业务调用必须经过授权服务。 */
    @ArchTest
    static final ArchRule REPOSITORIES_STAY_BEHIND_SERVICES = classes()
            .that().resideInAPackage("..hosts.repository..")
            .should().onlyBeAccessed().byAnyPackage("..hosts.service.impl..", "..hosts.repository..");

    /** 共享请求与响应记录不反向依赖业务、控制器或持久化实现。 */
    @ArchTest
    static final ArchRule DTOS_REMAIN_INDEPENDENT = noClasses()
            .that().resideInAPackage("..hosts.dto..")
            .should().dependOnClassesThat().resideInAnyPackage(
                    "..hosts.controller..", "..hosts.service..", "..hosts.repository..", "..hosts.validation..");

    /** 主机持久化复用 MyBatis 映射，防止仓储重新构建 JDBC 查询与行映射。 */
    @ArchTest
    static final ArchRule REPOSITORIES_DO_NOT_REINTRODUCE_JDBC = noClasses()
            .that().resideInAPackage("..hosts.repository..")
            .should().dependOnClassesThat().resideInAnyPackage("org.springframework.jdbc..", "java.sql..");
}
