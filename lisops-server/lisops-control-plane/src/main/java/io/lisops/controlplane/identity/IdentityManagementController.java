package io.lisops.controlplane.identity;

import io.lisops.foundation.http.ApiResponse;
import io.lisops.foundation.security.RequiresAction;
import jakarta.validation.Valid;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1")
@RequiresAction("identity:manage")
public class IdentityManagementController {
    private final IdentityManagementService identities;
    public IdentityManagementController(IdentityManagementService identities) { this.identities = identities; }
    @GetMapping("/users") public ApiResponse<List<IdentityDtos.UserView>> users() { return ApiResponse.success(identities.users()); }
    @PostMapping("/users") public ApiResponse<IdentityDtos.UserView> createUser(@Valid @RequestBody IdentityDtos.CreateUser submitted) { return ApiResponse.success(identities.createUser(submitted)); }
    @PatchMapping("/users/{id}") public ApiResponse<IdentityDtos.UserView> updateUser(@PathVariable UUID id, @Valid @RequestBody IdentityDtos.UpdateUser submitted) { return ApiResponse.success(identities.updateUser(id, submitted)); }
    @PostMapping("/users/{id}/password") public ApiResponse<Void> resetPassword(@PathVariable UUID id, @Valid @RequestBody IdentityDtos.ResetPassword submitted) { identities.resetPassword(id, submitted.password()); return ApiResponse.success(null); }
    @DeleteMapping("/users/{id}") public ApiResponse<Void> deleteUser(@PathVariable UUID id) { identities.deleteUser(id); return ApiResponse.success(null); }
    @GetMapping("/roles") public ApiResponse<List<IdentityDtos.RoleView>> roles() { return ApiResponse.success(identities.roles()); }
    @PostMapping("/roles") public ApiResponse<IdentityDtos.RoleView> createRole(@Valid @RequestBody IdentityDtos.CreateRole submitted) { return ApiResponse.success(identities.createRole(submitted)); }
    @PutMapping("/roles/{id}") public ApiResponse<IdentityDtos.RoleView> updateRole(@PathVariable UUID id, @Valid @RequestBody IdentityDtos.UpdateRole submitted) { return ApiResponse.success(identities.updateRole(id, submitted)); }
    @DeleteMapping("/roles/{id}") public ApiResponse<Void> deleteRole(@PathVariable UUID id) { identities.deleteRole(id); return ApiResponse.success(null); }
    @GetMapping("/permissions") public ApiResponse<Set<String>> permissions() { return ApiResponse.success(IdentityActions.ALL); }
}
