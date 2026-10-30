package io.lisops.controlplane.identity.integration;

import io.lisops.controlplane.identity.service.BootstrapAdminService;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.util.Set;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/** 首次启动时读取受限的一次性密码文件，成功初始化后删除该文件。 */
@Component
public class BootstrapAdminRunner implements ApplicationRunner {
    private final BootstrapAdminService bootstrap;
    private final Environment environment;
    /**
     * 注入初始化业务与环境配置，仅在首次启动时读取一次性文件。
     *
     * @param bootstrap 仅在无账户时初始化首位管理员的服务
     * @param environment 读取一次性管理员初始化配置的 Spring 环境
     */
    public BootstrapAdminRunner(BootstrapAdminService bootstrap, Environment environment) { this.bootstrap = bootstrap; this.environment = environment; }

    /**
     * 首次初始化时校验并读取一次性密码文件；删除失败触发事务回滚，避免半完成状态。
     *
     * @param arguments Spring Boot 已解析的应用启动参数，本初始化流程不读取其内容
     * @throws IOException 密码文件读取或初始化后的删除失败，初始化事务须回滚
     * @throws IllegalArgumentException 首次管理员未配置受限的有效一次性密码文件
     */
    @Override
    @Transactional(rollbackFor = IOException.class)
    public void run(ApplicationArguments arguments) throws IOException {
        if (!bootstrap.requiresInitialization()) return;
        String configured = environment.getProperty("lisops.security.bootstrap-password-file");
        if (configured == null || configured.isBlank()) throw new IllegalArgumentException("First administrator requires a one-time restricted password file");
        Path file = Path.of(configured);
        validateFile(file);
        String password = Files.readString(file, StandardCharsets.UTF_8);
        if (bootstrap.initialize(environment.getProperty("lisops.security.bootstrap-username"), password)) Files.delete(file);
    }

    /**
     * 要求绝对路径、普通文件和有限大小，并校验可验证的文件访问权限。
     *
     * @param file 保存一次性管理员密码或测试夹具的受限普通文件路径
     * @throws IOException 读取文件大小或访问权限失败
     * @throws IllegalArgumentException 文件路径、类型、大小或访问权限不满足保密要求
     */
    private static void validateFile(Path file) throws IOException {
        if (!file.isAbsolute() || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) > 512) {
            throw new IllegalArgumentException("bootstrap password file invalid");
        }
        if (file.getFileSystem().supportedFileAttributeViews().contains("posix")) {
            var permissions = Files.getPosixFilePermissions(file, LinkOption.NOFOLLOW_LINKS);
            if (permissions.stream().anyMatch(Set.of(PosixFilePermission.GROUP_READ, PosixFilePermission.OTHERS_READ,
                    PosixFilePermission.GROUP_WRITE, PosixFilePermission.OTHERS_WRITE)::contains)) {
                throw new IllegalArgumentException("bootstrap password file must be restricted to its owner");
            }
        } else validateAcl(file);
    }

    /**
     * 在非 POSIX 文件系统拒绝对非所有者开放的敏感文件权限。
     *
     * @param file 保存一次性管理员密码或测试夹具的受限普通文件路径
     * @throws IOException 读取文件所有者或 ACL 失败
     * @throws IllegalArgumentException 权限无法验证，或非所有者具有敏感访问权
     */
    private static void validateAcl(Path file) throws IOException {
        var view = Files.getFileAttributeView(file, AclFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
        if (view == null) throw new IllegalArgumentException("bootstrap password file requires verifiable access controls");
        var owner = view.getOwner();
        Set<AclEntryPermission> sensitive = Set.of(AclEntryPermission.READ_DATA, AclEntryPermission.WRITE_DATA,
                AclEntryPermission.APPEND_DATA, AclEntryPermission.WRITE_ACL, AclEntryPermission.WRITE_OWNER, AclEntryPermission.DELETE);
        for (var entry : view.getAcl()) {
            if (entry.type() == AclEntryType.ALLOW && !entry.principal().equals(owner)
                    && entry.permissions().stream().anyMatch(sensitive::contains)) {
                throw new IllegalArgumentException("bootstrap password file must be restricted to its owner");
            }
        }
    }
}
