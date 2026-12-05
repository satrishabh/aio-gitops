package com.aio.platform.security;

import com.aio.platform.domain.AppUser;
import com.aio.platform.repo.AppUserRepo;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Service;

/**
 * The acting user's current entitlement, for work that runs without their session (queued releases, resumed
 * onboarding, webhook builds) and for sessions opened before a suspension. Only explicit signals refuse: an
 * administrator's suspension, or a tier below business recorded at the user's last login. Unknown users and rows
 * from before tiers were recorded are not refused, since there is nothing to judge them by.
 */
@Service
public class Entitlements {
    static final Duration TTL = Duration.ofSeconds(30);

    private final AppUserRepo users;
    private final Map<String, Cached> cache = new ConcurrentHashMap<>();

    private record Cached(String refusal, Instant at) {}

    public Entitlements(AppUserRepo users) {
        this.users = users;
    }

    /** Why work on behalf of {@code subject} must not run now, or null when it may. Cached for 30 seconds. */
    public String refusal(String subject) {
        if (subject == null) return null; // system work, or rows without an owner: nothing to check
        Cached c = cache.get(subject);
        if (c != null && c.at().plus(TTL).isAfter(Instant.now())) return c.refusal();
        String refusal = users.findBySubject(subject).map(Entitlements::judge).orElse(null);
        cache.put(subject, new Cached(refusal, Instant.now()));
        return refusal;
    }

    static String judge(AppUser u) {
        if (u.suspendedAt != null) return u.login + " is suspended";
        if ("community".equals(u.accessTier)) return u.login + " no longer has business access";
        return null;
    }

    /** Only a suspension blocks an interactive session: the tier is re-read from the identity provider at sign-in. */
    public boolean suspended(String subject) {
        String r = refusal(subject);
        return r != null && r.endsWith(" is suspended");
    }

    public void forget(String subject) {
        if (subject != null) cache.remove(subject);
    }
}
