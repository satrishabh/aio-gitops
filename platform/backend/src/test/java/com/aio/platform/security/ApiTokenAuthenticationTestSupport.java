package com.aio.platform.security;

import com.aio.platform.config.AppProperties;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.springframework.security.oauth2.jwt.Jwt;
import static org.mockito.Mockito.*;

/** Test tokens and policies shared by the API token tests. */
public final class ApiTokenAuthenticationTestSupport {
    public static final String ISSUER = "https://profile.sarvaikam.com/realms/aio";

    private ApiTokenAuthenticationTestSupport() {}

    public static AioAccessPolicy policy(List<String> users, List<String> roles) {
        AppProperties props = mock(AppProperties.class);
        when(props.security()).thenReturn(new AppProperties.Security(users, roles, List.of(), List.of()));
        return new AioAccessPolicy(props);
    }

    /** A new sign-up: no AIO roles, email verified or not. */
    public static Jwt newcomer(String azp, String sub, boolean emailVerified) {
        return Jwt.withTokenValue("t").header("alg", "RS256").issuer(ISSUER).subject(sub).audience(List.of("aio-platform"))
                .claim("preferred_username", sub).claim("email_verified", emailVerified).claim("azp", azp)
                .issuedAt(Instant.now()).expiresAt(Instant.now().plusSeconds(300)).build();
    }

    public static Jwt token(String azp, String sub, String... clientRoles) {
        var b = Jwt.withTokenValue("t").header("alg", "RS256")
                .issuer(ISSUER).subject(sub).audience(List.of("aio-platform"))
                .claim("preferred_username", sub).issuedAt(Instant.now()).expiresAt(Instant.now().plusSeconds(300))
                .claim("resource_access", Map.of("aio-platform", Map.of("roles", List.of(clientRoles))));
        if (azp != null) b.claim("azp", azp);
        return b.build();
    }
}
