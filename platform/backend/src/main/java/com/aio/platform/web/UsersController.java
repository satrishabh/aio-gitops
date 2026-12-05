package com.aio.platform.web;

import com.aio.platform.domain.AppUser;
import com.aio.platform.repo.AppUserRepo;
import com.aio.platform.security.Entitlements;
import com.aio.platform.security.UserScope;
import com.aio.platform.service.AuditService;
import java.time.Instant;
import java.util.NoSuchElementException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.core.user.OAuth2User;
import org.springframework.web.bind.annotation.*;

/**
 * Administrator actions on AIO users (admin-only in SecurityConfig). Suspending stops sign-in, open sessions and
 * work queued on the user's behalf; it does not touch the identity provider account.
 */
@RestController
@RequestMapping("/api/users/{id}")
public class UsersController {
    private final AppUserRepo users;
    private final Entitlements entitlements;
    private final AuditService audit;

    public UsersController(AppUserRepo users, Entitlements entitlements, AuditService audit) {
        this.users = users;
        this.entitlements = entitlements;
        this.audit = audit;
    }

    @PostMapping("/suspend")
    public AppUser suspend(@PathVariable Long id, @AuthenticationPrincipal OAuth2User me) {
        AppUser u = users.findById(id).orElseThrow(NoSuchElementException::new);
        if (u.subject != null && u.subject.equals(UserScope.subject(me)))
            throw new IllegalArgumentException("you cannot suspend your own account");
        if (u.suspendedAt == null) {
            u.suspendedAt = Instant.now();
            u.suspendedBy = Me.login(me);
            u = users.save(u);
            audit.record(Me.login(me), "user.suspend", u.login, null);
        }
        entitlements.forget(u.subject);
        return u;
    }

    @PostMapping("/reinstate")
    public AppUser reinstate(@PathVariable Long id, @AuthenticationPrincipal OAuth2User me) {
        AppUser u = users.findById(id).orElseThrow(NoSuchElementException::new);
        if (u.suspendedAt != null) {
            u.suspendedAt = null;
            u.suspendedBy = null;
            u = users.save(u);
            audit.record(Me.login(me), "user.reinstate", u.login, null);
        }
        entitlements.forget(u.subject);
        return u;
    }
}
