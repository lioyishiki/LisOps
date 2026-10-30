package io.lisops.apigateway.browser;

import java.util.ArrayList;
import java.util.Set;
import org.springframework.cloud.gateway.filter.headers.HttpHeadersFilter;
import org.springframework.core.Ordered;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.web.server.ServerWebExchange;

/** 仅允许浏览器合同中的上游响应头，本地追踪与安全头仍由外层过滤链拥有。 */
public final class GatewayResponseHeadersFilter implements HttpHeadersFilter, Ordered {
    private static final Set<String> ALLOWED = Set.of("Set-Cookie", "Content-Type", "Cache-Control",
            "Content-Disposition", "X-Content-Type-Options");

    /** @return 在官方响应头处理完成后执行最终允许列表的顺序 */
    @Override public int getOrder() { return Ordered.LOWEST_PRECEDENCE; }

    /**
     * @param type 官方正在执行的头过滤方向
     * @return 仅参与响应头过滤
     */
    @Override public boolean supports(Type type) { return Type.RESPONSE.equals(type); }

    /**
     * 不传播 Location、上游长度或压缩元信息，实际正文已经由官方客户端解压及预读。
     *
     * @param input 官方客户端收到的上游响应头
     * @param exchange 当前路由请求
     * @return 允许传播的多值响应头或合成路由固定 JSON 类型
     */
    @Override public HttpHeaders filter(HttpHeaders input, ServerWebExchange exchange) {
        HttpHeaders outgoing = new HttpHeaders();
        if (exchange.getRequest().getURI().getPath().equals("/foundation/ai/diagnose")) {
            outgoing.setContentType(MediaType.APPLICATION_JSON);
        } else {
            ALLOWED.forEach(name -> {
                if (input.containsKey(name)) outgoing.put(name, new ArrayList<>(input.get(name)));
            });
        }
        return outgoing;
    }
}
