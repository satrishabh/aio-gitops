package com.aio.platform.security;

import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.DisabledException;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.oauth2.core.user.OAuth2User;
import org.springframework.security.oauth2.jwt.Jwt;
import static org.assertj.core.api.Assertions.*;

class ApiTokenAuthenticationTest {
    static final String ISSUER = ApiTokenAuthenticationTestSupport.ISSUER;
    static AioAccessPolicy policy(List<String> users, List<String> roles) { return ApiTokenAuthenticationTestSupport.policy(users, roles); }
    static Jwt token(String azp, String sub, String... roles) { return ApiTokenAuthenticationTestSupport.token(azp, sub, roles); }

    static Set<String> names(java.util.Collection<? extends GrantedAuthority> a) {
        return a.stream().map(GrantedAuthority::getAuthority).collect(java.util.stream.Collectors.toSet());
    }

    @Test void approvedAppAndAllowedRoleGetTheSameTierAsThePortal() {
        var auth = new ApiTokenAuthentication(policy(List.of(), List.of("aio-business")), Set.of("sarvaikam-assistant"))
                .convert(token("sarvaikam-assistant", "alice", "aio-business"));
        assertThat(names(auth.getAuthorities())).containsExactlyInAnyOrder(AioAuthorization.BUSINESS, AioAuthorization.COMMUNITY);
        OAuth2User user = (OAuth2User) auth.getPrincipal();
        assertThat(user.getName()).isEqualTo("alice");
        // Ownership checks build "issuer|sub" from the principal, exactly as for a portal session.
        assertThat(UserScope.subject(user)).isEqualTo(ISSUER + "|alice");
        assertThat(AioAuthorization.tier(user)).isEqualTo("business");
    }

    @Test void allowlistedUserIsAdmin() {
        var auth = new ApiTokenAuthentication(policy(List.of("root"), List.of()), Set.of("sarvaikam-assistant"))
                .convert(token("sarvaikam-assistant", "root"));
        assertThat(names(auth.getAuthorities())).contains(AioAuthorization.ADMIN, AioAuthorization.APPROVER);
    }

    @Test void tokensFromOtherClientsAreRefused() {
        var conv = new ApiTokenAuthentication(policy(List.of(), List.of("aio-business")), Set.of("sarvaikam-assistant"));
        assertThatThrownBy(() -> conv.convert(token("some-other-app", "alice", "aio-business"))).isInstanceOf(BadCredentialsException.class);
        assertThatThrownBy(() -> conv.convert(token(null, "alice", "aio-business"))).isInstanceOf(BadCredentialsException.class);
    }

    @Test void sameAllowlistAsThePortalAndFailsClosed() {
        var conv = new ApiTokenAuthentication(policy(List.of(), List.of("aio-business")), Set.of("sarvaikam-assistant"));
        assertThatThrownBy(() -> conv.convert(token("sarvaikam-assistant", "mallory"))).isInstanceOf(DisabledException.class);
        var noPolicy = new ApiTokenAuthentication(policy(List.of(), List.of()), Set.of("sarvaikam-assistant"));
        assertThatThrownBy(() -> noPolicy.convert(token("sarvaikam-assistant", "alice", "aio-admin"))).isInstanceOf(DisabledException.class);
    }

    @Test void verifiedSignUpsOfAnOpenAppGetAppUserOnly() {
        var policy = policy(List.of(), List.of("aio-business", "aio-community"));
        var open = new ApiTokenAuthentication(policy, Set.of("sarvaikam-assistant", "aio-helper"), Set.of("sarvaikam-assistant"));
        var auth = open.convert(ApiTokenAuthenticationTestSupport.newcomer("sarvaikam-assistant", "newbie", true));
        assertThat(auth.getAuthorities()).extracting(Object::toString).containsExactly(AioAuthorization.APP_USER);
        // not verified, or another app, or open sign-up off: refused as before
        assertThatThrownBy(() -> open.convert(ApiTokenAuthenticationTestSupport.newcomer("sarvaikam-assistant", "newbie", false))).isInstanceOf(DisabledException.class);
        assertThatThrownBy(() -> open.convert(ApiTokenAuthenticationTestSupport.newcomer("aio-helper", "newbie", true))).isInstanceOf(DisabledException.class);
        var closed = new ApiTokenAuthentication(policy, Set.of("sarvaikam-assistant"));
        assertThatThrownBy(() -> closed.convert(ApiTokenAuthenticationTestSupport.newcomer("sarvaikam-assistant", "newbie", true))).isInstanceOf(DisabledException.class);
        // approved users keep their tier
        assertThat(open.convert(token("sarvaikam-assistant", "alice", "aio-business")).getAuthorities()).extracting(Object::toString).contains(AioAuthorization.BUSINESS);
    }
}
