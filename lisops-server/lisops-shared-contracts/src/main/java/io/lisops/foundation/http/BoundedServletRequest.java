package io.lisops.foundation.http;

import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import java.io.IOException;

public final class BoundedServletRequest extends HttpServletRequestWrapper {
    private final ServletInputStream body;

    public BoundedServletRequest(HttpServletRequest request, int maximumBytes) throws IOException {
        super(request);
        if (maximumBytes < 1) throw new IllegalArgumentException("HTTP body limit must be positive");
        body = new BoundedInput(request.getInputStream(), maximumBytes);
    }

    @Override public ServletInputStream getInputStream() { return body; }

    private static final class BoundedInput extends ServletInputStream {
        private final ServletInputStream source;
        private final int maximumBytes;
        private long received;

        BoundedInput(ServletInputStream source, int maximumBytes) { this.source=source; this.maximumBytes=maximumBytes; }

        @Override public int read() throws IOException {
            requireWithinLimit();
            int next=source.read();
            if (next>=0) recordReceived(1);
            return next;
        }

        @Override public int read(byte[] destination,int offset,int length) throws IOException {
            java.util.Objects.checkFromIndexSize(offset,length,destination.length);
            if (length==0) return 0;
            requireWithinLimit();
            int count=source.read(destination,offset,(int)Math.min(length,(long)maximumBytes-received+1));
            if (count>0) recordReceived(count);
            return count;
        }

        private void recordReceived(int count) throws IOException {
            received+=count;
            requireWithinLimit();
        }

        private void requireWithinLimit() throws IOException {
            if (received>maximumBytes) throw new IOException("HTTP_REQUEST_BODY_TOO_LARGE");
        }

        @Override public boolean isFinished() { return source.isFinished(); }
        @Override public boolean isReady() { return source.isReady(); }
        @Override public void setReadListener(ReadListener listener) { source.setReadListener(listener); }
    }
}
