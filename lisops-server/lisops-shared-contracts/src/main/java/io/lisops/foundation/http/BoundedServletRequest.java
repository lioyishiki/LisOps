package io.lisops.foundation.http;

import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import java.io.IOException;

/** 包装请求输入流并累计实际读取字节，防止未知 Content-Length 绕过请求体上限。 */
public final class BoundedServletRequest extends HttpServletRequestWrapper {
    private final ServletInputStream body;

    /** 验证请求体上限并包装原始流，不依赖客户端声明的长度。 */
    public BoundedServletRequest(HttpServletRequest request, int maximumBytes) throws IOException {
        super(request);
        if (maximumBytes < 1) throw new IllegalArgumentException("HTTP body limit must be positive");
        body = new BoundedInput(request.getInputStream(), maximumBytes);
    }

    /** 返回受大小限制的单一输入流，后续读取继续共享累计计数。 */
    @Override public ServletInputStream getInputStream() { return body; }

    /** 在流读取层限制累计请求体字节，超限后持续拒绝继续读取。 */
    private static final class BoundedInput extends ServletInputStream {
        private final ServletInputStream source;
        private final int maximumBytes;
        private long received;

        /** 保存底层输入流和允许的最大实际读取字节数。 */
        BoundedInput(ServletInputStream source, int maximumBytes) { this.source=source; this.maximumBytes=maximumBytes; }

        /** 读取一个字节或有界字节块；允许读到边界并探测额外一字节以识别超限。 */
        @Override public int read() throws IOException {
            requireWithinLimit();
            int next=source.read();
            if (next>=0) recordReceived(1);
            return next;
        }

        /** 读取一个字节或有界字节块；允许读到边界并探测额外一字节以识别超限。 */
        @Override public int read(byte[] destination,int offset,int length) throws IOException {
            java.util.Objects.checkFromIndexSize(offset,length,destination.length);
            if (length==0) return 0;
            requireWithinLimit();
            // 多读至多一字节用于区分恰好上限和真正超限，不能仅信任 Content-Length。
            int count=source.read(destination,offset,(int)Math.min(length,(long)maximumBytes-received+1));
            if (count>0) recordReceived(count);
            return count;
        }

        /** 累计实际收到的字节并立即检查是否越过上限。 */
        private void recordReceived(int count) throws IOException {
            received+=count;
            requireWithinLimit();
        }

        /** 在每次读取前后检查累计长度，确保超限不能通过重试变成成功。 */
        private void requireWithinLimit() throws IOException {
            if (received>maximumBytes) throw new IOException("HTTP_REQUEST_BODY_TOO_LARGE");
        }

        /** 沿用底层流的完成状态，不改变 Servlet 异步读取语义。 */
        @Override public boolean isFinished() { return source.isFinished(); }
        /** 沿用底层流的可读状态，限长逻辑仅约束实际读取。 */
        @Override public boolean isReady() { return source.isReady(); }
        /** 把异步读取监听器交给底层 Servlet 流。 */
        @Override public void setReadListener(ReadListener listener) { source.setReadListener(listener); }
    }
}
