package com.aio.platform.web;

import com.aio.platform.service.DeletionWorkflow;
import com.aio.platform.service.OnboardingWorkflow;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Admin overview of background operations: unfinished project setups and project deletions.
 * Retries go through the existing owner/admin endpoints. Admin-only in SecurityConfig.
 */
@RestController
public class OperationsController {
    private final OnboardingWorkflow onboarding;
    private final DeletionWorkflow deletion;

    public OperationsController(OnboardingWorkflow onboarding, DeletionWorkflow deletion) {
        this.onboarding = onboarding;
        this.deletion = deletion;
    }

    @GetMapping("/api/operations")
    public Map<String, Object> overview() {
        return Map.of("onboarding", onboarding.unfinished(), "deletions", deletion.list());
    }
}
