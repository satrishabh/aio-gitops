package com.aio.platform.config;

import com.aio.platform.security.ProfileOidcUserService;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AuthorizeHttpRequestsConfigurer;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.client.oidc.web.logout.OidcClientInitiatedLogoutSuccessHandler;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.HttpStatusEntryPoint;
import org.springframework.security.web.authentication.www.BasicAuthenticationFilter;
import org.springframework.security.web.csrf.CookieCsrfTokenRepository;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.security.web.csrf.CsrfTokenRequestAttributeHandler;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.web.filter.OncePerRequestFilter;

@Configuration
public class SecurityConfig {

    @Bean
    public SecurityFilterChain filterChain(HttpSecurity http, ProfileOidcUserService userService,
                                           ClientRegistrationRepository clients,
                                           com.aio.platform.security.Entitlements entitlements) throws Exception {
        var oidcLogout = new OidcClientInitiatedLogoutSuccessHandler(clients);
        oidcLogout.setPostLogoutRedirectUri("{baseUrl}/login");
        http
            .authorizeHttpRequests(a -> apiRules(a)
                .anyRequest().permitAll()) // static SPA assets + client-side routes
            .oauth2Login(o -> o
                .loginPage("/login")
                .userInfoEndpoint(u -> u.oidcUserService(userService))
                .defaultSuccessUrl("/", true)
                .failureUrl("/login?error"))
            .logout(l -> l.logoutUrl("/logout").logoutSuccessHandler(oidcLogout))
            .exceptionHandling(e -> e.defaultAuthenticationEntryPointFor(
                new HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED), PathPatternRequestMatcher.withDefaults().matcher("/api/**")))
            .csrf(c -> c
                .csrfTokenRepository(CookieCsrfTokenRepository.withHttpOnlyFalse())
                .csrfTokenRequestHandler(new CsrfTokenRequestAttributeHandler())
                .ignoringRequestMatchers("/api/webhooks/**", "/api/mail/unsubscribe")) // HMAC signature / unsubscribe token instead
            .addFilterAfter(new CsrfCookieFilter(), BasicAuthenticationFilter.class)
            .addFilterAfter(new SuspendedSessionFilter(entitlements), CsrfCookieFilter.class);
        return http.build();
    }

    /**
     * Ends the session of a user an administrator suspended after they signed in: their next API call gets 401
     * (the SPA then shows the login page, where sign-in is refused). Checked at most every 30 s per user.
     */
    static final class SuspendedSessionFilter extends OncePerRequestFilter {
        private final com.aio.platform.security.Entitlements entitlements;

        SuspendedSessionFilter(com.aio.platform.security.Entitlements entitlements) {
            this.entitlements = entitlements;
        }

        @Override
        protected boolean shouldNotFilter(HttpServletRequest req) {
            String path = req.getRequestURI();
            return !path.startsWith("/api/") || path.startsWith("/api/webhooks/");
        }

        @Override
        protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
                throws ServletException, IOException {
            String subject = com.aio.platform.security.UserScope.subject();
            if (subject != null && entitlements.suspended(subject)) {
                var session = req.getSession(false);
                if (session != null) session.invalidate();
                org.springframework.security.core.context.SecurityContextHolder.clearContext();
                res.setStatus(HttpStatus.UNAUTHORIZED.value());
                res.setContentType("application/json");
                res.getWriter().write("{\"message\":\"This AIO account is suspended\"}");
                return;
            }
            chain.doFilter(req, res);
        }
    }

    /** Who may call which API. Shared by the portal session chain and the API token chain ({@link ApiTokenSecurityConfig}). */
    static AuthorizeHttpRequestsConfigurer<HttpSecurity>.AuthorizationManagerRequestMatcherRegistry apiRules(
            AuthorizeHttpRequestsConfigurer<HttpSecurity>.AuthorizationManagerRequestMatcherRegistry a) {
        return a
                .requestMatchers("/api/webhooks/**", "/actuator/health/**", "/actuator/health").permitAll()
                .requestMatchers("/api/mail/unsubscribe").permitAll() // the random token in the mail link is the credential
                .requestMatchers("/api/me").hasAnyRole("AIO_ADMIN", "AIO_BUSINESS", "AIO_COMMUNITY")
                .requestMatchers("/api/ai/**").hasAnyRole("AIO_ADMIN", "AIO_BUSINESS", "AIO_COMMUNITY", "AIO_APP_USER") // platform Claude, capped per user
                .requestMatchers("/api/workspace", "/api/workspace/**").hasAnyRole("AIO_ADMIN", "AIO_BUSINESS", "AIO_COMMUNITY", "AIO_APP_USER") // each user's own documents
                .requestMatchers("/api/mail/preferences").hasAnyRole("AIO_ADMIN", "AIO_BUSINESS", "AIO_COMMUNITY", "AIO_APP_USER") // each user's own consent
                .requestMatchers("/api/users", "/api/users/**", "/api/tenants", "/api/tenants/**", "/api/clusters", "/api/clusters/**", "/api/connectors", "/api/connectors/**",
                        "/api/deletions", "/api/deletions/**", "/api/operations").hasRole("AIO_ADMIN")
                .requestMatchers(HttpMethod.GET, "/api/projects", "/api/metrics", "/api/environments").hasAnyRole("AIO_ADMIN", "AIO_BUSINESS", "AIO_COMMUNITY")
                .requestMatchers("/api/environments/**").hasRole("AIO_ADMIN")
                .requestMatchers(HttpMethod.POST, "/api/environments").hasRole("AIO_ADMIN")
                .requestMatchers("/api/**").hasAnyRole("AIO_ADMIN", "AIO_BUSINESS");
    }

    /** Forces the deferred CSRF token to load so the XSRF-TOKEN cookie is always sent to the SPA. */
    static final class CsrfCookieFilter extends OncePerRequestFilter {
        @Override
        protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
                throws ServletException, IOException {
            CsrfToken token = (CsrfToken) req.getAttribute(CsrfToken.class.getName());
            if (token != null) token.getToken();
            chain.doFilter(req, res);
        }
    }
}
