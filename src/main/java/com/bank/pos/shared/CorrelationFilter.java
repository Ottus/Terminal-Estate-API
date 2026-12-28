package com.bank.pos.shared;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class CorrelationFilter extends OncePerRequestFilter {

    private static final Pattern SAFE_CORRELATION_ID = Pattern.compile("^[A-Za-z0-9\\-_.]{1,64}$");

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain) throws ServletException, IOException {
        String rawHeader = request.getHeader(CorrelationContext.HEADER_NAME);
        String correlationId = (rawHeader != null && SAFE_CORRELATION_ID.matcher(rawHeader.trim()).matches())
                ? rawHeader.trim()
                : UUID.randomUUID().toString();
        response.setHeader(CorrelationContext.HEADER_NAME, correlationId);

        CorrelationContext.CorrelationInfo info = new CorrelationContext.CorrelationInfo(correlationId, null);
        AtomicReference<ServletException> servletEx = new AtomicReference<>();
        AtomicReference<IOException> ioEx = new AtomicReference<>();
        ScopedValue.where(CorrelationContext.CURRENT, info).run(() -> {
            try {
                filterChain.doFilter(request, response);
            } catch (ServletException ex) {
                servletEx.set(ex);
            } catch (IOException ex) {
                ioEx.set(ex);
            }
        });
        if (servletEx.get() != null) {
            throw servletEx.get();
        }
        if (ioEx.get() != null) {
            throw ioEx.get();
        }
    }
}
