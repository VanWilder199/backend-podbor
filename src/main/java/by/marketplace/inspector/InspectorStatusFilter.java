package by.marketplace.inspector;

import by.marketplace.inspector.service.InspectorService;
import by.marketplace.shared.exception.AppException;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.HandlerExceptionResolver;

import java.io.IOException;

public class InspectorStatusFilter extends OncePerRequestFilter {
    private final InspectorService inspectorService;
    private final HandlerExceptionResolver handlerExceptionResolver;

    public InspectorStatusFilter(InspectorService inspectorService, HandlerExceptionResolver handlerExceptionResolver) {
        this.inspectorService = inspectorService;
        this.handlerExceptionResolver = handlerExceptionResolver;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) throws ServletException {
        String uri = request.getRequestURI();
        return  !uri.startsWith("/inspector/reports") && !uri.startsWith("/inspector/media");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain) throws ServletException, IOException {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();

        if (auth != null && auth.getPrincipal() instanceof  TelegramUser user) {
            try {
                inspectorService.requireVerified(user.id());
            } catch (AppException e ) {
                handlerExceptionResolver.resolveException(request,response,null,e);
                return;
            }
        }
        filterChain.doFilter(request,response);
    }
}
