package io.lisops.apigateway.browser;

import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import org.springframework.web.servlet.function.ServerRequest;

/** 在发现和转发之前限制原始正文，官方代理仍从 Servlet 流读取已验证字节。 */
final class BufferedGatewayRequest extends HttpServletRequestWrapper {
    private final byte[] content;

    /**
     * 仅由完成大小检查的工厂调用，避免另一条无限缓存路径。
     *
     * @param incoming 原始同步 Servlet 请求
     * @param content 已通过 64 KiB 限长检查的原始正文
     */
    private BufferedGatewayRequest(HttpServletRequest incoming, byte[] content) {
        super(incoming);
        this.content = content;
    }

    /**
     * 空正文和恰好 64 KiB 可转发；多一字节立即拒绝，未知长度也执行同一边界。
     *
     * @param incoming 经过安全链的真实功能请求
     * @return 可供官方代理读取有界正文的 Spring 请求
     * @throws IOException 读取浏览器正文失败
     */
    static ServerRequest read(ServerRequest incoming) throws IOException {
        byte[] content = incoming.servletRequest().getInputStream().readNBytes(65537);
        if (content.length > 65536) throw GatewayForwardingHandler.oversizedRequest();
        return ServerRequest.create(new BufferedGatewayRequest(incoming.servletRequest(), content), incoming.messageConverters());
    }

    /** @return 官方同步代理可重复取得的已验证正文流，不再读取浏览器连接 */
    @Override public ServletInputStream getInputStream() {
        ByteArrayInputStream source = new ByteArrayInputStream(content);
        return new ServletInputStream() {
            /** @return 当前内存流是否已经耗尽 */
            @Override public boolean isFinished() { return source.available() == 0; }
            /** @return 已缓冲正文始终可以立即读取 */
            @Override public boolean isReady() { return true; }
            /**
             * 官方代理在同步 Servlet 链内读取，未启动异步时注册监听依法应拒绝。
             * 若改用异步处理器，须改用容器支持的非阻塞缓存流，不能沿用此同步包装。
             *
             * @param listener 请求非阻塞读取的监听器
             * @throws IllegalStateException 当前 Servlet 请求未启动异步处理
             */
            @Override public void setReadListener(ReadListener listener) {
                throw new IllegalStateException("Gateway forwarding uses synchronous buffered requests");
            }
            /** @return 下一原始字节，耗尽时为 -1 */
            @Override public int read() { return source.read(); }
            /**
             * 按原始字节块读取，不重新解析或序列化 JSON。
             *
             * @param target 接收原始字节的数组
             * @param offset 数组写入起点
             * @param length 本次最多读取字节数
             * @return 本次读取数，耗尽时为 -1
             */
            @Override public int read(byte[] target, int offset, int length) { return source.read(target, offset, length); }
        };
    }
}
