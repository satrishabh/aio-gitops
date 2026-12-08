package com.aio.platform.security;

import com.aio.platform.config.AppProperties;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.core.user.OAuth2User;
import org.springframework.stereotype.Component;

/**
 * Who may use AIO and with which tier. One policy for both ways in: the portal's browser session
 * ({@link ProfileOidcUserService}) and API tokens from approved apps ({@link ApiTokenAuthentication}).
 */
@Component
public class AioAccessPolicy {
    private static final Logger log = LoggerFactory.getLogger(AioAccessPolicy.class);
    /** The AIO client in Keycloak whose client roles (aio-admin, aio-business, aio-approver) set the tier. */
    public static final String AIO_CLIENT = "aio-platform";

    private final AppProperties props;

    public AioAccessPolicy(AppProperties props) { this.props = props; }

    /** Realm roles plus aio-platform client roles, lower-cased. */
    public Set<String> identityRoles(OAuth2User user) {
        Set<String> roles = new LinkedHashSet<>(ProfileIdentity.realmRoles(user));
        roles.addAll(ProfileIdentity.clientRoles(user, AIO_CLIENT));
        return roles;
    }

    /** Fails closed: with no ALLOWED_USERS / ALLOWED_ROLES configured, nobody gets in. */
    public boolean isAllowed(OAuth2User user) {
        var security = props.security();
        if (!security.allowedOrgs().isEmpty()) {
            log.warn("ALLOWED_ORGS is ignored for OIDC login; use ALLOWED_USERS or ALLOWED_ROLES");
        }
        if (security.allowedUsers().isEmpty() && security.allowedRoles().isEmpty()) {
            log.warn("No allowed-users/allowed-roles configured; denying OIDC user {}", ProfileIdentity.login(user));
            return false;
        }
        return isAllowlistedUser(user) || identityRoles(user).stream().anyMatch(security.allowedRoles()::contains);
    }

    public boolean isAllowlistedUser(OAuth2User user) {
        return ProfileIdentity.allowlistCandidates(user).stream().anyMatch(props.security().allowedUsers()::contains);
    }

    /** The user's own authorities plus the AIO tier ones. */
    public Set<GrantedAuthority> authorities(OAuth2User user, Collection<? extends GrantedAuthority> base) {
        Set<String> clientRoles = ProfileIdentity.clientRoles(user, AIO_CLIENT);
        Set<GrantedAuthority> authorities = new LinkedHashSet<>(base);
        if (isAllowlistedUser(user) || clientRoles.contains("aio-admin")) {
            authorities.add(new SimpleGrantedAuthority(AioAuthorization.ADMIN));
            authorities.add(new SimpleGrantedAuthority(AioAuthorization.BUSINESS));
            authorities.add(new SimpleGrantedAuthority(AioAuthorization.COMMUNITY));
            authorities.add(new SimpleGrantedAuthority(AioAuthorization.APPROVER));
        } else if (clientRoles.contains("aio-business")) {
            authorities.add(new SimpleGrantedAuthority(AioAuthorization.BUSINESS));
            authorities.add(new SimpleGrantedAuthority(AioAuthorization.COMMUNITY));
        } else {
            authorities.add(new SimpleGrantedAuthority(AioAuthorization.COMMUNITY));
        }
        if (clientRoles.contains("aio-approver")) {
            authorities.add(new SimpleGrantedAuthority(AioAuthorization.APPROVER));
        }
        return authorities;
    }
}
