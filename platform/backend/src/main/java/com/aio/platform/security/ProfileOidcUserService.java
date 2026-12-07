package com.aio.platform.security;

import com.aio.platform.domain.AppUser;
import com.aio.platform.repo.AppUserRepo;
import com.aio.platform.service.AuditService;
import java.time.Instant;
import java.util.Set;
import org.springframework.security.oauth2.client.oidc.userinfo.OidcUserRequest;
import org.springframework.security.oauth2.client.oidc.userinfo.OidcUserService;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.oidc.user.DefaultOidcUser;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.stereotype.Service;

/** Loads a User Profile Manager identity, enforces AIO access policy, and records the user. */
@Service
public class ProfileOidcUserService extends OidcUserService {

    private final AioAccessPolicy policy;
    private final AppUserRepo users;
    private final AuditService audit;

    public ProfileOidcUserService(AioAccessPolicy policy, AppUserRepo users, AuditService audit) {
        this.policy = policy;
        this.users = users;
        this.audit = audit;
    }

    @Override
    public OidcUser loadUser(OidcUserRequest request) throws OAuth2AuthenticationException {
        OidcUser user = super.loadUser(request);
        String login = ProfileIdentity.login(user);

        if (!policy.isAllowed(user)) {
            audit.record(login, "login.denied", null, "issuer=user-profile-manager");
            throw new OAuth2AuthenticationException(new OAuth2Error("access_denied"),
                    "User Profile Manager account is not allowed to access AIO");
        }

        String subject = user.getIssuer() + "|" + user.getSubject();
        AppUser appUser = users.findBySubject(subject)
                .or(() -> users.findByLogin(login).filter(existing -> existing.subject == null))
                .orElseGet(AppUser::new);
        if (appUser.id == null && users.findByLogin(login).filter(existing -> existing.subject != null
                && !subject.equals(existing.subject)).isPresent()) {
            throw new OAuth2AuthenticationException(new OAuth2Error("access_denied"), "Account identity conflict; contact an administrator");
        }
        if (appUser.suspendedAt != null) {
            audit.record(login, "login.denied", null, "suspended by " + appUser.suspendedBy, subject);
            throw new OAuth2AuthenticationException(new OAuth2Error("access_denied"),
                    "This AIO account is suspended; contact an administrator");
        }
        OidcUser result = withAioAuthorities(user);
        appUser.subject = subject;
        appUser.login = login;
        appUser.name = ProfileIdentity.name(user);
        appUser.avatarUrl = ProfileIdentity.avatarUrl(user);
        appUser.lastLoginAt = Instant.now();
        appUser.accessTier = AioAuthorization.tier(result); // background work re-checks this (Entitlements)
        users.save(appUser);
        audit.record(login, "login", null, "issuer=user-profile-manager", subject);
        return result;
    }

    private OidcUser withAioAuthorities(OidcUser user) {
        Set<GrantedAuthority> authorities = policy.authorities(user, user.getAuthorities());
        if (user.getUserInfo() == null) {
            return new DefaultOidcUser(authorities, user.getIdToken(), "preferred_username");
        }
        return new DefaultOidcUser(authorities, user.getIdToken(), user.getUserInfo(), "preferred_username");
    }
}
