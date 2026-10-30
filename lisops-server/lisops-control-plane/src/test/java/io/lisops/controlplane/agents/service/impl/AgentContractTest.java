package io.lisops.controlplane.agents.service.impl;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.lisops.contracts.EntityId;
import io.lisops.controlplane.agents.dto.AgentTypes;
import io.lisops.controlplane.agents.validation.AgentText;
import io.lisops.foundation.http.ApiException;
import io.lisops.foundation.security.SecurityRedis;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static io.lisops.controlplane.support.TestEntityIds.nextId;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 验证探针契约中的平台值、有效能力、文本边界与路由精度。 */
class AgentContractTest {
    /** 验证补充平面字符按码点计长，边界内可用、超长和空白均拒绝。 */
    @Test void textLimitsCountUnicodeCodePointsConsistentlyWithWireSchemas() {
        AgentText.requireBounded("😀".repeat(253),253);
        assertThatThrownBy(()->AgentText.requireBounded("😀".repeat(254),253)).isInstanceOf(ApiException.class);
        assertThatThrownBy(()->AgentText.requireBounded(" ",253)).isInstanceOf(ApiException.class);
    }
    /**
     * 验证平台协议值精确匹配，执行等未开放能力不会进入有效能力集合。
     *
     * @throws Exception JSON 消息或路由样本的编解码操作失败
     */
    @Test void wirePlatformsAndEffectiveCapabilitiesAreExplicit() throws Exception {
        var json=new ObjectMapper().registerModule(new io.lisops.foundation.http.EntityIdJsonModule());
        assertThat(json.writeValueAsString(AgentTypes.Platform.LINUX)).isEqualTo("\"linux-amd64\"");
        assertThat(json.readValue("\"windows-amd64\"",AgentTypes.Platform.class)).isEqualTo(AgentTypes.Platform.WINDOWS);
        assertThatThrownBy(()->json.readValue("\"linux\"",AgentTypes.Platform.class)).isInstanceOf(com.fasterxml.jackson.core.JsonProcessingException.class);
        assertThat(AgentCredentialServiceImpl.effective(List.of("EXEC","PTY","FILES","DOCKER","UNKNOWN","HEARTBEAT","BASIC_INFO","HEARTBEAT")))
                .containsExactly("BASIC_INFO","HEARTBEAT");
    }
    /** 验证非法页码、数量和排序注入在访问数据库前即被拒绝。 */
    @Test void pageAndSortBoundariesRejectBeforeSql() {
        for (int size:List.of(-1,0,101,Integer.MAX_VALUE)) assertThatThrownBy(()->new AgentTypes.Filter(1,size,null,"createdAt","asc")).isInstanceOf(ApiException.class);
        assertThatThrownBy(()->new AgentTypes.Filter(0,20,null,"createdAt","asc")).isInstanceOf(ApiException.class);
        assertThatThrownBy(()->new AgentTypes.Filter(1,20,null,"name;DROP TABLE agents","asc")).isInstanceOf(ApiException.class);
        new AgentTypes.Filter(Integer.MAX_VALUE,100,null,"lastValidHeartbeatAt","desc");
    }
    /**
     * 验证最高安全整数代际仍可精确匹配，缺失、过期、损坏或错代际租约均失效。
     *
     * @throws Exception JSON 消息或路由样本的编解码操作失败
     */
    @Test void routeMissingExpiredCorruptAndMismatchedEpochAreRejected() throws Exception {
        Instant now=Instant.parse("2026-10-26T00:00:00Z");EntityId id=nextId();
        var connection=new AgentTypes.Connection(id,"gateway-a","connection-a",9007199254740991L,"g".repeat(43));
        var redis=mock(SecurityRedis.class);var json=new ObjectMapper().registerModule(new io.lisops.foundation.http.EntityIdJsonModule());
        var verifier=new AgentRouteVerifierImpl(redis,json,Clock.fixed(now,ZoneOffset.UTC));
        String key="agent-route:"+id;assertThat(verifier.current(connection)).isFalse();
        var route=new java.util.HashMap<String,String>(Map.of("agentId",id.toString(),"gatewayId","gateway-a","connectionId","connection-a",
                "epoch","9007199254740991","recoveryGeneration","g".repeat(43),"leaseExpiresAt",now.plusSeconds(30).toString()));
        when(redis.get(key)).thenReturn(json.writeValueAsString(route));assertThat(verifier.current(connection)).isTrue();
        route.put("epoch","9007199254740990");when(redis.get(key)).thenReturn(json.writeValueAsString(route));assertThat(verifier.current(connection)).isFalse();
        route.put("epoch","9007199254740991");route.put("leaseExpiresAt",now.toString());when(redis.get(key)).thenReturn(json.writeValueAsString(route));assertThat(verifier.current(connection)).isFalse();
        when(redis.get(key)).thenReturn("{broken");assertThat(verifier.current(connection)).isFalse();
    }
}
