package com.bank.pos.auth.internal;

import com.bank.pos.auth.AuthenticatedActor;
import com.bank.pos.shared.CorrelationContext;
import com.bank.pos.shared.CorrelationContext.CorrelationInfo;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.authentication.WebAuthenticationDetailsSource;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

@Component
public class JwtAuthenticationFilter extends OncePerRequestFilter {

    private static final String BEARER_PREFIX = "Bearer ";

    private final JwtService jwtService;

    public JwtAuthenticationFilter(JwtService jwtService) {
        this.jwtService = jwtService;
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain) throws ServletException, IOException {
        String authHeader = new ServletServerHttpRequest(request)
                .getHeaders()
                .getFirst(HttpHeaders.AUTHORIZATION);
        if (authHeader == null || !authHeader.startsWith(BEARER_PREFIX)) {
            filterChain.doFilter(request, response);
            return;
        }

        Optional<AuthenticatedActor> maybeActor = jwtService.authenticateToken(
                authHeader.substring(BEARER_PREFIX.length()).trim());
        if (maybeActor.isEmpty()) {
            SecurityContextHolder.clearContext();
            filterChain.doFilter(request, response);
            return;
        }

        AuthenticatedActor actor = maybeActor.get();
        UsernamePasswordAuthenticationToken auth = new UsernamePasswordAuthenticationToken(
                actor, null, List.of(new SimpleGrantedAuthority("ROLE_" + actor.role().name())));
        auth.setDetails(new WebAuthenticationDetailsSource().buildDetails(request));
        SecurityContextHolder.getContext().setAuthentication(auth);

        CorrelationInfo updated = CorrelationContext.current()
                .map(info -> info.withActorId(actor.userId()))
                .orElseGet(() -> new CorrelationInfo(CorrelationContext.correlationIdOrDefault(), actor.userId()));

        AtomicReference<ServletException> servletEx = new AtomicReference<>();
        AtomicReference<IOException> ioEx = new AtomicReference<>();
        ScopedValue.where(CorrelationContext.CURRENT, updated).run(() -> {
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
