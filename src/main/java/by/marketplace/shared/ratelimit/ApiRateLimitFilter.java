package by.marketplace.shared.ratelimit;

import by.marketplace.shared.exception.AppException;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.HandlerExceptionResolver;

import java.io.IOException;

@Slf4j
@Component
public class ApiRateLimitFilter extends OncePerRequestFilter {
    private static final String NAMESPACE = "api";
    private static final int REQUESTS_PER_MINUTE = 60;
    private static final int WINDOW_SECONDS = 60;

    private final DbRateLimiter dbRateLimiter;
    private final HandlerExceptionResolver handlerExceptionResolver;

    public ApiRateLimitFilter(DbRateLimiter dbRateLimiter, HandlerExceptionResolver handlerExceptionResolver) {
        this.dbRateLimiter = dbRateLimiter;
        this.handlerExceptionResolver = handlerExceptionResolver;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (!isRateLimitedPath(request.getRequestURI())) {
            chain.doFilter(request, response);
            return;
        }

        try {
            dbRateLimiter.tryConsume(NAMESPACE, request.getRemoteAddr(), REQUESTS_PER_MINUTE, WINDOW_SECONDS);
            chain.doFilter(request, response);
        } catch (AppException e) {
            log.debug("API rate limit exceeded: path={}, remoteAddr={}",
                    request.getRequestURI(), request.getRemoteAddr());
            response.setHeader("Retry-After", String.valueOf(WINDOW_SECONDS));
            handlerExceptionResolver.resolveException(request, response, null, e);
        }
    }

    private boolean isRateLimitedPath(String uri) {
        return uri.startsWith("/reports/view")
                || uri.startsWith("/webhooks/")
                || uri.startsWith("/cars/");
    }
}