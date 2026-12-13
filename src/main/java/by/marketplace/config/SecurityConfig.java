package by.marketplace.config;


import by.marketplace.auth.JwtAuthFilter;
import by.marketplace.auth.service.JwtService;
import by.marketplace.inspector.InspectorStatusFilter;
import by.marketplace.inspector.TelegramAuthFilter;
import by.marketplace.inspector.TelegramInitDataValidator;
import by.marketplace.inspector.service.InspectorService;
import by.marketplace.shared.exception.AppException;
import by.marketplace.shared.exception.ErrorCode;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.AccessDeniedHandler;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.web.servlet.HandlerExceptionResolver;

import static by.marketplace.inspector.TelegramAuthFilter.ERROR_NAME;

@Slf4j
@Configuration
public class SecurityConfig {

    @Bean @Order(1)
    public SecurityFilterChain filterChain(
            HttpSecurity http,
            TelegramInitDataValidator validator,
            AuthenticationEntryPoint authenticationEntryPoint,
            InspectorService inspectorService,
            HandlerExceptionResolver handlerExceptionResolver
    ) throws Exception {
        http.securityMatcher("/inspector/**")
                .csrf(AbstractHttpConfigurer::disable)
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth
                        .anyRequest().authenticated())
                .exceptionHandling(ex -> ex.authenticationEntryPoint(authenticationEntryPoint))
                .addFilterBefore(new TelegramAuthFilter(validator), UsernamePasswordAuthenticationFilter.class)
                .addFilterAfter(new InspectorStatusFilter(inspectorService, handlerExceptionResolver),TelegramAuthFilter.class);
        return http.build();
    }

    @Bean @Order(2)
    public SecurityFilterChain adminChain(
            HttpSecurity http,
            JwtService jwtService,
            AuthenticationEntryPoint authenticationEntryPoint,
            AccessDeniedHandler accessDeniedHandler
    ) throws Exception {
        http.securityMatcher("/admin/**")
                .csrf(AbstractHttpConfigurer::disable)
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/admin/auth/**").permitAll()
                        .anyRequest().hasRole("ADMIN"))
                .exceptionHandling(ex -> ex
                        .authenticationEntryPoint(authenticationEntryPoint)
                        .accessDeniedHandler(accessDeniedHandler))
                .addFilterBefore(new JwtAuthFilter(jwtService), UsernamePasswordAuthenticationFilter.class);
        return http.build();
    }


    @Bean @Order(3)
    public SecurityFilterChain defaultChain(
            HttpSecurity http,
            JwtService jwtService,
            AuthenticationEntryPoint authenticationEntryPoint
    ) throws Exception {
        http.csrf(AbstractHttpConfigurer::disable)
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/auth/**").permitAll()
                        .requestMatchers("/error").permitAll()
                        .requestMatchers("/reports/view").permitAll()
                        .requestMatchers("/webhooks/**").permitAll()
                        .requestMatchers("v3/api-docs/**", "/swagger-ui/**", "/swagger-ui.html").permitAll()
                        .anyRequest().authenticated())
                .exceptionHandling(ex -> ex.authenticationEntryPoint(authenticationEntryPoint))
                .addFilterBefore(new JwtAuthFilter(jwtService), UsernamePasswordAuthenticationFilter.class);
        return http.build();
    }

    @Bean
    public AccessDeniedHandler accessDeniedHandler(@Qualifier("handlerExceptionResolver")HandlerExceptionResolver handlerExceptionResolver) {
        return (request, response, ex) -> {
            log.warn("Access denied: path={} principal={}", request.getRequestURI(), request.getUserPrincipal());
            handlerExceptionResolver.resolveException(request,response,null, new AppException(ErrorCode.FORBIDDEN));
        };
    }

    @Bean
    public AuthenticationEntryPoint authenticationEntryPoint(@Qualifier("handlerExceptionResolver")HandlerExceptionResolver handlerExceptionResolver) {
        return (request, response, authException) -> {
            Object error = request.getAttribute(ERROR_NAME);
            ErrorCode code = error instanceof ErrorCode ? (ErrorCode) error : ErrorCode.UNAUTHORIZED;
            log.debug("Authentication required: path={}", request.getRequestURI());
           handlerExceptionResolver.resolveException(request,response,null, new AppException(code));
        };
    }

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }
}
