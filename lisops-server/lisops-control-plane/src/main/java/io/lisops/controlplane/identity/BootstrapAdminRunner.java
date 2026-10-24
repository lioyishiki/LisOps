package io.lisops.controlplane.identity;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.util.Set;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
public class BootstrapAdminRunner implements ApplicationRunner {
    private final BootstrapAdminService bootstrap;
    private final Environment environment;
    public BootstrapAdminRunner(BootstrapAdminService bootstrap, Environment environment) { this.bootstrap = bootstrap; this.environment = environment; }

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
