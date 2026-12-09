package com.aio.platform.repo;

import com.aio.platform.domain.MailPreference;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface MailPreferenceRepo extends JpaRepository<MailPreference, String> {
    Optional<MailPreference> findByUnsubscribeToken(String unsubscribeToken);
}
