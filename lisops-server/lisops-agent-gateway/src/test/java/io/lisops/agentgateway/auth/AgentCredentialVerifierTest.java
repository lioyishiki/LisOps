package io.lisops.agentgateway.auth;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.lisops.foundation.config.RuntimeProperties;
import io.lisops.foundation.http.ApiException;
import java.util.List;
import org.junit.jupiter.api.Test;

/** 验证新凭据版本只绑定规范十进制实体身份，并在不合法请求上停止远程调用。 */
class AgentCredentialVerifierTest {
    private final AgentControlClient control = mock(AgentControlClient.class);
    private final AgentCredentialVerifier verifier = new AgentCredentialVerifier(control,
            new RuntimeProperties("agent-gateway", "gateway-test", "test", null, null, null));

    /** 非规范、溢出或旧 UUID 身份不得请求控制面或获得连接。 */
    @Test
    void rejectsInvalidEntityIdsBeforeRemoteAuthentication() {
        for (String id : List.of("0", "01", "+1", "9223372036854775808", "00000000-0000-0000-0000-000000000001")) {
            assertEquals("AGENT_AUTH_REJECTED", assertThrows(ApiException.class,
                    () -> verifier.authenticate(id, credential("lisagent2", id))).code());
        }
        assertThrows(ApiException.class, () -> verifier.authenticate("9007199254740993", credential("lisagent1", "9007199254740993")));
        verifyNoInteractions(control);
    }

    /** 控制面返回相同身份和代际后，大于 2^53 的身份保持逐位一致。 */
    @Test
    void acceptsCurrentCredentialWithoutConvertingIdentityToNumber() {
        String id = "9007199254740993";
        var json = new ObjectMapper();
        var authenticated = json.createObjectNode().put("agentId", id).put("recoveryGeneration", "g".repeat(43));
        var allocation = authenticated.deepCopy().put("connectionEpoch", 1);
        when(control.authenticate(eq(id), anyString())).thenReturn(authenticated);
        when(control.allocate(any(), anyString(), anyString())).thenReturn(allocation);
        var connection = verifier.authenticate(id, credential("lisagent2", id));
        assertEquals(id, connection.route().agentId());
        assertEquals("1", connection.route().epoch());
    }

    /**
     * 构造无真实认证效力的格式夹具，秘密只使用固定测试文本。
     *
     * @param version 要验证的凭据前缀
     * @param id 要验证的实体身份文本
     * @return 仅用于 mocked 控制面的格式化 Authorization 头
     */
    private static String credential(String version, String id) {
        return "Bearer " + version + "." + "g".repeat(43) + "." + id + "." + "s".repeat(43);
    }
}
