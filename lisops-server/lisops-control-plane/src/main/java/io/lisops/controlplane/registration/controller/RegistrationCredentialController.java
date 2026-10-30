package io.lisops.controlplane.registration.controller;

import io.lisops.contracts.EntityId;
import io.lisops.controlplane.registration.dto.CredentialMetadata;
import io.lisops.controlplane.registration.dto.RegistrationTypes;
import io.lisops.controlplane.registration.service.RegistrationCredentialIssuer;
import io.lisops.controlplane.registration.service.RegistrationCredentialService;
import io.lisops.foundation.http.ApiResponse;
import io.lisops.foundation.security.RequiresAction;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 提供主机注册凭证签发、分页查询和撤销的授权接口。 */
@RestController
@RequestMapping("/api/v1/hosts/{hostId}/registration-credentials")
public class RegistrationCredentialController {
    private final RegistrationCredentialIssuer issuer;
    private final RegistrationCredentialService credentials;

    /**
     * 注入凭证签发与生命周期管理服务。
     *
     * @param issuer 核对主机授权并限制频率的注册凭证签发服务
     * @param credentials 注册凭证生命周期管理服务
     */
    public RegistrationCredentialController(RegistrationCredentialIssuer issuer, RegistrationCredentialService credentials) {
        this.issuer = issuer;
        this.credentials = credentials;
    }

    /**
     * 签发一次性注册凭证并禁止响应缓存，明文只在本次响应公开。
     *
     * @param hostId 目标主机资产的唯一标识
     * @param request 可省略的空签发请求，凭证范围由路径主机确定
     * @return 禁止缓存的成功响应，包含元数据与本次唯一公开的一次性凭证明文
     */
    @PostMapping
    @RequiresAction("credential:issue")
    public ResponseEntity<ApiResponse<RegistrationTypes.IssuedCredential>> issue(@PathVariable EntityId hostId,
            @RequestBody(required = false) IssueRequest request) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.success(issuer.issue(hostId)));
    }

    /** 标识凭证签发接口接受的空请求结构。 */
    public record IssueRequest() {}

    /**
     * 返回指定主机的凭证分页元数据，不返回任何明文或摘要。
     *
     * @param hostId 目标主机资产的唯一标识
     * @param page 从 1 开始的请求页码
     * @param size 每页记录数，业务查询上限为 100
     * @return 成功响应，其中 data 为指定主机的不含秘密凭证元数据当前页与总数
     */
    @GetMapping
    @RequiresAction("credential:read")
    public ApiResponse<RegistrationTypes.CredentialPage> list(@PathVariable EntityId hostId,
            @RequestParam(defaultValue = "1") int page, @RequestParam(defaultValue = "20") int size) {
        return ApiResponse.success(credentials.list(hostId, page, size));
    }

    /**
     * 查询指定主机下的凭证生命周期元数据。
     *
     * @param hostId 目标主机资产的唯一标识
     * @param credentialId 目标一次性注册凭证标识
     * @return 成功响应，其中 data 为不含凭据秘密和摘要的生命周期元数据
     */
    @GetMapping("/{credentialId}")
    @RequiresAction("credential:read")
    public ApiResponse<CredentialMetadata> detail(@PathVariable EntityId hostId, @PathVariable EntityId credentialId) {
        return ApiResponse.success(credentials.detail(hostId, credentialId));
    }

    /**
     * 撤销指定主机尚可撤销的注册凭证。
     *
     * @param hostId 目标主机资产的唯一标识
     * @param credentialId 目标一次性注册凭证标识
     * @return 成功响应，其中 data 为不含凭据秘密和摘要的生命周期元数据
     */
    @DeleteMapping("/{credentialId}")
    @RequiresAction("credential:revoke")
    public ApiResponse<CredentialMetadata> revoke(@PathVariable EntityId hostId, @PathVariable EntityId credentialId) {
        return ApiResponse.success(credentials.revoke(hostId, credentialId));
    }
}
