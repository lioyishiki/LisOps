package io.lisops.foundation.health;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.lisops.foundation.http.ApiResponse;
import io.lisops.foundation.integration.DependencyProperties;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

@Component
@Order(20)
public class ManagementAccessFilter extends OncePerRequestFilter {
    private final byte[] expected;
    private final ObjectMapper json;

    public ManagementAccessFilter(DependencyProperties dependencies, ObjectMapper json) {
        expected = dependencies.diagnosticToken().getBytes(StandardCharsets.UTF_8); this.json = json;
    }

    @Override protected boolean shouldNotFilter(HttpServletRequest request) {
        // Probe services enforce their own identity boundary; diagnostic credentials must not grant service access.
        String path = request.getRequestURI().substring(request.getContextPath().length());
        if (path.startsWith("/internal/agent/v1/")) return true;
        return !request.getServletPath().startsWith("/internal/")
                && !request.getRequestURI().startsWith("/internal/");
    }

    @Override protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                             FilterChain chain) throws IOException, ServletException {
        String supplied = request.getHeader("X-Lisops-Diagnostic-Token");
        if (supplied == null) supplied = request.getHeader("Authorization");
        if (supplied != null && supplied.startsWith("Bearer ")) supplied = supplied.substring(7);
        if (supplied != null && MessageDigest.isEqual(expected, supplied.getBytes(StandardCharsets.UTF_8))) {
            chain.doFilter(request, response); return;
        }
        response.setStatus(401); response.setContentType("application/json");
        json.writeValue(response.getOutputStream(), ApiResponse.failure("UNAUTHENTICATED", "需要内部身份"));
    }
}
