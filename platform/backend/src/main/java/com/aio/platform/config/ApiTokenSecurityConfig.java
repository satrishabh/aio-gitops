package com.aio.platform.config;

import com.aio.platform.security.AioAccessPolicy;
import com.aio.platform.security.ApiTokenAuthentication;
import com.aio.platform.security.Entitlements;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.jwt.SupplierJwtDecoder;
import org.springframework.security.oauth2.server.resource.web.authentication.BearerTokenAuthenticationFilter;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.HttpStatusEntryPoint;
import org.springframework.security.web.util.matcher.RequestMatcher;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

/**
 * API tokens for approved apps, such as the Sarvaikam assistant: a browser app that signed the user in with
 * the same Keycloak realm calls {@code /api/**} with {@code Authorization: Bearer <access token>}.
 *
 * <ul>
 *   <li>Off unless {@code AIO_API_TOKENS_ENABLED=true}. Without it, bearer calls get 401 as before.</li>
 *   <li>The token must be signed by the realm ({@code OIDC_ISSUER_URI}), unexpired, have {@code aio-platform}
 *       in its audience, and be issued to a client in {@code AIO_API_TOKEN_CLIENTS} ({@code azp}).</li>
 *   <li>Same allowlist, tiers, ownership scoping and suspension check as a portal session
 *       ({@link SecurityConfig#apiRules}, {@link AioAccessPolicy}).</li>
 *   <li>Clients in {@code AIO_API_TOKEN_WRITE_CLIENTS} may also create a project from a template and start a build
 *       (sandboxes, for the AIO Helper); nothing else, and only within the user's own role.</li>
 *   <li>Read-only unless {@code AIO_API_TOKENS_READ_ONLY=false}: only GET and HEAD are allowed, plus the
 *       capped AI gateway ({@code /api/ai/**}), which changes nothing on the platform, and the user's own
 *       workspace documents ({@code /api/workspace/**}).</li>
 *   <li>Stateless: no session and no cookies, so CSRF does not apply. Cross-origin calls only from
 *       {@code AIO_API_TOKEN_ORIGINS}, without credentials.</li>
 * </ul>
 */
@Configuration
@ConditionalOnProperty(name = "app.api-tokens.enabled", havingValue = "true")
public class ApiTokenSecurityConfig {
    static final String AUDIENCE = AioAccessPolicy.AIO_CLIENT;

    @Bean
    @Order(1) // before the portal chain, which matches everything
    public SecurityFilterChain apiTokenChain(HttpSecurity http, AioAccessPolicy policy, Entitlements entitlements,
                                             ObjectProvider<JwtDecoder> decoders,
                                             @Value("${spring.security.oauth2.client.provider.profile.issuer-uri}") String issuer,
                                             @Value("${app.api-tokens.clients:sarvaikam-assistant}") String clients,
                                             @Value("${app.api-tokens.allowed-origins:}") String origins,
                                             @Value("${app.api-tokens.read-only:true}") boolean readOnly,
                                             @Value("${app.api-tokens.write-clients:}") String writeClients,
                                             @Value("${app.api-tokens.open-signup-clients:}") String openClients) throws Exception {
        JwtDecoder decoder = decoders.getIfAvailable(() -> decoder(issuer));
        http
            .securityMatcher(apiTokenRequests())
            .cors(c -> c.configurationSource(cors(csv(origins), readOnly)))
            .csrf(c -> c.disable()) // bearer tokens are never sent automatically by a browser
            .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
            .requestCache(r -> r.disable())
            .authorizeHttpRequests(a -> {
                a.requestMatchers(HttpMethod.OPTIONS, "/api/**").permitAll(); // CORS preflight carries no token
                if (readOnly) {
                    // Read-only, except the AI gateway (asking Claude changes nothing on the platform, and is capped per
                    // user) and the user's own workspace documents (they touch nothing but that user's data).
                    // Apps in AIO_API_TOKEN_WRITE_CLIENTS (such as aio-helper) may also start sandboxes: create a project
                    // from a template and start a build. The usual role rules below still decide who may.
                    Set<String> writers = csv(writeClients);
                    a.requestMatchers(req -> !"GET".equals(req.getMethod()) && !"HEAD".equals(req.getMethod())
                            && !path(req).startsWith("/api/ai/") && !path(req).startsWith("/api/workspace/")
                            && !path(req).equals("/api/mail/preferences")
                            && !(sandboxWrite(req) && fromClient(writers))).denyAll();
                }
                SecurityConfig.apiRules(a).anyRequest().denyAll();
            })
            .oauth2ResourceServer(o -> o
                .jwt(j -> j.decoder(decoder).jwtAuthenticationConverter(new ApiTokenAuthentication(policy, csv(clients), csv(openClients))))
                .authenticationEntryPoint(new HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED)))
            .exceptionHandling(e -> e.authenticationEntryPoint(new HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED)))
            .addFilterAfter(new SecurityConfig.SuspendedSessionFilter(entitlements), BearerTokenAuthenticationFilter.class);
        return http.build();
    }

    /** The only changes a write client may make: create a project from a template, start a build of a project. */
    static boolean sandboxWrite(HttpServletRequest req) {
        if (!"POST".equals(req.getMethod())) return false;
        String p = path(req);
        return p.equals("/api/templates/create") || p.matches("/api/projects/\\d+/runs");
    }

    /** Whether the current token was issued to one of these clients (its azp claim). */
    static boolean fromClient(Set<String> clients) {
        if (clients.isEmpty()) return false;
        var auth = org.springframework.security.core.context.SecurityContextHolder.getContext().getAuthentication();
        if (!(auth != null && auth.getPrincipal() instanceof org.springframework.security.oauth2.core.user.OAuth2User u)) return false;
        Object azp = u.getAttribute("azp");
        return azp != null && clients.contains(azp.toString());
    }

    /** /api/** calls that carry a bearer token, and CORS preflights for them. Everything else is the portal's. */
    static RequestMatcher apiTokenRequests() {
        return req -> path(req).startsWith("/api/") && !path(req).startsWith("/api/webhooks/") && (bearer(req) || preflight(req));
    }

    private static String path(HttpServletRequest req) {
        String uri = req.getRequestURI(), ctx = req.getContextPath();
        return ctx != null && !ctx.isEmpty() && uri.startsWith(ctx) ? uri.substring(ctx.length()) : uri;
    }

    private static boolean bearer(HttpServletRequest req) {
        String h = req.getHeader("Authorization");
        return h != null && h.regionMatches(true, 0, "Bearer ", 0, 7);
    }

    private static boolean preflight(HttpServletRequest req) {
        return "OPTIONS".equals(req.getMethod()) && req.getHeader("Origin") != null
                && req.getHeader("Access-Control-Request-Method") != null;
    }

    /** Fetches the realm's keys on first use, so a Keycloak hiccup at startup can't stop the portal. */
    static JwtDecoder decoder(String issuer) {
        return new SupplierJwtDecoder(() -> {
            NimbusJwtDecoder d = NimbusJwtDecoder.withIssuerLocation(issuer).build();
            d.setJwtValidator(validator(issuer));
            return d;
        });
    }

    static OAuth2TokenValidator<Jwt> validator(String issuer) {
        OAuth2TokenValidator<Jwt> audience = jwt -> jwt.getAudience() != null && jwt.getAudience().contains(AUDIENCE)
                ? OAuth2TokenValidatorResult.success()
                : OAuth2TokenValidatorResult.failure(new OAuth2Error("invalid_token", "The token is not meant for AIO (audience)", null));
        return new DelegatingOAuth2TokenValidator<>(JwtValidators.createDefaultWithIssuer(issuer), audience);
    }

    static UrlBasedCorsConfigurationSource cors(Set<String> origins, boolean readOnly) {
        CorsConfiguration c = new CorsConfiguration();
        c.setAllowedOrigins(List.copyOf(origins)); // empty = no cross-origin browser calls at all
        c.setAllowedMethods(readOnly ? List.of("GET", "HEAD") : List.of("GET", "HEAD", "POST", "PUT", "PATCH", "DELETE"));
        c.setAllowedHeaders(List.of("Authorization", "Content-Type"));
        c.setAllowCredentials(false);
        c.setMaxAge(600L);
        CorsConfiguration ai = new CorsConfiguration(c);
        ai.setAllowedMethods(List.of("GET", "POST"));
        CorsConfiguration ws = new CorsConfiguration(c);
        ws.setAllowedMethods(List.of("GET", "PUT", "DELETE"));
        ws.setAllowedHeaders(List.of("Authorization", "Content-Type", "If-Match", "If-None-Match"));
        ws.setExposedHeaders(List.of("ETag"));
        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/api/ai/**", ai); // first match wins
        source.registerCorsConfiguration("/api/workspace", ws);
        source.registerCorsConfiguration("/api/workspace/**", ws);
        CorsConfiguration mail = new CorsConfiguration(c);
        mail.setAllowedMethods(List.of("GET", "PUT", "DELETE"));
        source.registerCorsConfiguration("/api/mail/preferences", mail);
        source.registerCorsConfiguration("/api/**", c);
        return source;
    }

    static Set<String> csv(String s) {
        return s == null ? Set.of() : Arrays.stream(s.split(",")).map(String::trim).filter(x -> !x.isEmpty()).collect(Collectors.toUnmodifiableSet());
    }
}
