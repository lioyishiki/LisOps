package io.lisops.controlplane;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;

/** 固定控制面入口、服务合同、数据和跨业务依赖方向，阻止后续改动绕过用例边界。 */
@AnalyzeClasses(packages = "io.lisops.controlplane", importOptions = ImportOption.DoNotIncludeTests.class)
class BusinessArchitectureTest {
    private static final String[] BUSINESSES = {
        "identity", "hosts", "registration", "agents", "metrics", "alerts", "evidence", "audit", "task", "schedule"
    };

    /** HTTP 入口不直接访问持久化、事务实现或持久实体。 */
    @ArchTest
    static final ArchRule CONTROLLERS_USE_CONTRACTS = noClasses()
            .that().resideInAPackage("..controller..")
            .should().dependOnClassesThat().resideInAnyPackage(
                    "..service.impl..", "..repository..", "..mapper..", "..entity..");

    /** 服务包只放调用方使用的接口，具体执行和事务放在实现包。 */
    @ArchTest
    static final ArchRule SERVICE_CONTRACTS_ARE_INTERFACES = classes()
            .that().resideInAnyPackage(servicePackages())
            .should().beInterfaces();

    /** 服务合同不暴露仓储、HTTP 控制器或 Spring 装配类型。 */
    @ArchTest
    static final ArchRule SERVICE_CONTRACTS_HIDE_IMPLEMENTATION = noClasses()
            .that().resideInAnyPackage(servicePackages())
            .should().dependOnClassesThat().resideInAnyPackage(
                    "..service.impl..", "..repository..", "..mapper..", "..controller..", "org.springframework..");

    /** 传输数据不能反向引用用例、持久化或外部设施实现。 */
    @ArchTest
    static final ArchRule DTOS_REMAIN_INDEPENDENT = noClasses()
            .that().resideInAPackage("..dto..")
            .should().dependOnClassesThat().resideInAnyPackage(
                    "..controller..", "..service..", "..repository..", "..mapper..", "..integration..", "..entity..");

    /** 输入和质量规则不能依赖业务实现、数据库或设施适配。 */
    @ArchTest
    static final ArchRule VALIDATION_REMAINS_INDEPENDENT = noClasses()
            .that().resideInAPackage("..validation..")
            .should().dependOnClassesThat().resideInAnyPackage(
                    "..controller..", "..service.impl..", "..repository..", "..mapper..", "..integration..");

    /**
     * 跨业务只调用服务合同；离线恢复工具是显式装配入口，可为自己的事务连接构造审计实现。
     * @param imported 控制面生产类，不包含测试装配
     */
    @ArchTest
    static void crossBusinessCallsUseContracts(JavaClasses imported) {
        for (String business : BUSINESSES) {
            noClasses().that().resideOutsideOfPackages(
                            "io.lisops.controlplane." + business + "..", "..recovery.tool..")
                    .should().dependOnClassesThat().resideInAnyPackage(
                            "io.lisops.controlplane." + business + ".service.impl..",
                            "io.lisops.controlplane." + business + ".repository..",
                            "io.lisops.controlplane." + business + ".mapper..")
                    .check(imported);
        }
    }

    /**
     * 精确选择合同包，避免将 service.impl 子包中的实现误计为合同。
     * @return 当前业务实际存在的服务合同包
     */
    private static String[] servicePackages() {
        return java.util.Arrays.stream(BUSINESSES)
                .map(business -> "io.lisops.controlplane." + business + ".service")
                .toArray(String[]::new);
    }
}
