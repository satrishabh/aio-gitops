package com.aio.platform.security;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import org.springframework.core.convert.converter.Converter;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.DisabledException;
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.core.user.DefaultOAuth2User;
import org.springframework.security.oauth2.core.user.OAuth2User;
import org.springframework.security.oauth2.jwt.Jwt;

/**
 * Turns a verified access token (signature, issuer, audience and expiry already checked by the decoder)
 * into the same kind of principal a portal session has: an {@link OAuth2User} with the token's claims and
 * the AIO tier authorities. So {@code @AuthenticationPrincipal OAuth2User}, {@link UserScope} ownership
 * checks and {@code hasRole(...)} rules behave exactly as for the portal.
 *
 * <p>Only tokens issued to an approved client ({@code azp}) are accepted, and the same allowlist applies.
 */
public class ApiTokenAuthentication implements Converter<Jwt, AbstractAuthenticationToken> {
    public static final String REGISTRATION = "api-token";

    private final AioAccessPolicy policy;
    private final Set<String> clients;
    private final Set<String> openClients;

    public ApiTokenAuthentication(AioAccessPolicy policy, Set<String> clients) { this(policy, clients, Set.of()); }

    /**
     * `openClients`: apps whose users may use the app's own AIO features (Sarvaikam AI, their workspace, email choice)
     * right after signing up with a verified email, like learn.sarvaikam.com, without waiting for AIO approval. They get
     * only APP_USER; the portal and everything else still need an approved role.
     */
    public ApiTokenAuthentication(AioAccessPolicy policy, Set<String> clients, Set<String> openClients) {
        this.policy = policy;
        this.clients = Set.copyOf(clients);
        this.openClients = Set.copyOf(openClients);
    }

    @Override
    public AbstractAuthenticationToken convert(Jwt jwt) {
        String azp = jwt.getClaimAsString("azp");
        if (azp == null || !clients.contains(azp)) {
            throw new BadCredentialsException("Tokens from this app are not accepted by AIO");
        }
        if (jwt.getSubject() == null || jwt.getSubject().isBlank()) {
            throw new BadCredentialsException("Token has no subject");
        }
        Map<String, Object> claims = new LinkedHashMap<>(jwt.getClaims());
        // UserScope.subject() builds "issuer|sub" from these; keep the issuer as the same text the portal stores.
        if (jwt.getIssuer() != null) claims.put("iss", jwt.getIssuer().toString());
        String nameKey = claims.get("preferred_username") != null ? "preferred_username" : "sub";
        OAuth2User bare = new DefaultOAuth2User(Set.of(), claims, nameKey);
        if (!policy.isAllowed(bare)) {
            if (openClients.contains(azp) && Boolean.TRUE.equals(jwt.getClaimAsBoolean("email_verified"))) {
                OAuth2User appUser = new DefaultOAuth2User(Set.of(new SimpleGrantedAuthority(AioAuthorization.APP_USER)), claims, nameKey);
                return new OAuth2AuthenticationToken(appUser, appUser.getAuthorities(), REGISTRATION);
            }
            throw new DisabledException("This account is not allowed to access AIO");
        }
        OAuth2User user = new DefaultOAuth2User(policy.authorities(bare, Set.of()), claims, nameKey);
        return new OAuth2AuthenticationToken(user, user.getAuthorities(), REGISTRATION);
    }
}
