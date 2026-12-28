package com.querypilot.security;

import com.querypilot.constant.SecurityConstants;
import com.querypilot.service.JwtService;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.dao.DaoAuthenticationProvider;
import org.springframework.security.config.annotation.authentication.configuration.AuthenticationConfiguration;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.security.web.header.HeaderWriterFilter;
import org.springframework.web.filter.CorsFilter;

/**
 * Spring Security configuration for QueryPilot.
 * <p>
 * Wires the {@link CustomUserDetailsService} and {@link PasswordEncoder} into
 * a {@link DaoAuthenticationProvider}, exposing the resulting
 * {@link AuthenticationManager} used exclusively by the login flow to verify
 * credentials once. Every other request is authenticated solely by the
 * {@link JwtAuthenticationFilter}, inserted ahead of
 * {@link UsernamePasswordAuthenticationFilter}; {@code /auth/**} remains
 * public and everything else requires a valid token. The filter chain is
 * stateless with CSRF disabled — no {@link jakarta.servlet.http.HttpSession}
 * is ever created.
 * <p>
 * {@link JwtAuthenticationFilter} is instantiated directly here rather than
 * exposed as its own {@code @Bean}: Spring Boot auto-registers any
 * {@code Filter} bean with the servlet container, which would otherwise run
 * it a second time outside Spring Security's own chain.
 */
@Configuration
@EnableWebSecurity
public class SecurityConfig {

    private final CustomAuthenticationEntryPoint authenticationEntryPoint;
    private final CustomAccessDeniedHandler accessDeniedHandler;
    private final CustomUserDetailsService customUserDetailsService;
    private final JwtService jwtService;

    public SecurityConfig(CustomAuthenticationEntryPoint authenticationEntryPoint,
                           CustomAccessDeniedHandler accessDeniedHandler,
                           CustomUserDetailsService customUserDetailsService,
                           JwtService jwtService) {
        this.authenticationEntryPoint = authenticationEntryPoint;
        this.accessDeniedHandler = accessDeniedHandler;
        this.customUserDetailsService = customUserDetailsService;
        this.jwtService = jwtService;
    }

    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http) throws Exception {
        JwtAuthenticationFilter jwtAuthenticationFilter =
                new JwtAuthenticationFilter(jwtService, customUserDetailsService);

        http
                // CORS policy (M2): same-origin API, NO cross-origin access (docs/architecture/cors-policy.md). Spring
                // Security's own CORS support is switched off explicitly; the policy is one CorsFilter
                // (sameOriginOnlyCorsFilter) placed where Boot 3.2.4's implicit filter was.
                .cors(cors -> cors.disable())
                .addFilterAfter(sameOriginOnlyCorsFilter(), HeaderWriterFilter.class)
                .csrf(csrf -> csrf.disable())
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .exceptionHandling(exception -> exception
                        .authenticationEntryPoint(authenticationEntryPoint)
                        .accessDeniedHandler(accessDeniedHandler))
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers(SecurityConstants.PUBLIC_ENDPOINTS).permitAll()
                        .anyRequest().authenticated())
                .addFilterBefore(jwtAuthenticationFilter, UsernamePasswordAuthenticationFilter.class);

        return http.build();
    }

    /**
     * The CORS policy filter (M2, docs/architecture/cors-policy.md): no CORS mapping is registered (the configuration
     * source always answers null) and {@link SameOriginOnlyCorsProcessor} applies the same-origin
     * rules: Vary on every response, 403 for every cross-origin preflight, no Access-Control-*
     * header ever. Deliberately not a bean: a Filter bean would also be registered with the servlet
     * container and run a second time outside the security chain.
     */
    static CorsFilter sameOriginOnlyCorsFilter() {
        CorsFilter filter = new CorsFilter(request -> null);
        filter.setCorsProcessor(new SameOriginOnlyCorsProcessor());
        return filter;
    }

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    public DaoAuthenticationProvider daoAuthenticationProvider(PasswordEncoder passwordEncoder) {
        DaoAuthenticationProvider provider = new DaoAuthenticationProvider(customUserDetailsService);
        provider.setPasswordEncoder(passwordEncoder);
        return provider;
    }

    @Bean
    public AuthenticationManager authenticationManager(AuthenticationConfiguration authenticationConfiguration)
            throws Exception {
        return authenticationConfiguration.getAuthenticationManager();
    }
}
