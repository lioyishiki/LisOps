package io.lisops.foundation.http;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

/** 验证输入流在空正文、恰好上限和超限后重读场景的边界语义。 */
class BoundedServletRequestTest {
    /**
     * 验证空流及恰好上限可正常读到 EOF，零长度读取保持标准返回值。
     *
     * @throws Exception 测试请求输入流读取失败
     */
    @Test void emptyAndExactLimitBodiesReachEof() throws Exception {
        for (byte[] content:new byte[][]{new byte[0],new byte[8]}) {
            var request=new MockHttpServletRequest();request.setContent(content);
            var input=new BoundedServletRequest(request,8).getInputStream();
            assertThat(input.readAllBytes()).hasSize(content.length);
            assertThat(input.read()).isEqualTo(-1);
            assertThat(input.read(new byte[0],0,0)).isZero();
        }
    }
    /**
     * 验证超限会立即失败且后续读取持续拒绝，不会因部分消费变为成功。
     *
     * @throws Exception 测试请求输入流读取失败
     */
    @Test void chunkedOrKnownLengthOverrunCannotBeReadOrRetriedAsSuccess() throws Exception {
        var request=new MockHttpServletRequest();request.setContent(new byte[9]);
        var input=new BoundedServletRequest(request,8).getInputStream();
        assertThatThrownBy(input::readAllBytes).isInstanceOf(IOException.class).hasMessage("HTTP_REQUEST_BODY_TOO_LARGE");
        assertThatThrownBy(input::read).isInstanceOf(IOException.class);
        assertThatThrownBy(()->input.read(new byte[1],0,1)).isInstanceOf(IOException.class);
    }
}
