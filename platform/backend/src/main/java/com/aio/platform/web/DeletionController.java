package com.aio.platform.web;

import com.aio.platform.service.DeletionWorkflow;
import java.util.List;
import java.util.Map;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.core.user.OAuth2User;
import org.springframework.web.bind.annotation.*;

/** Admin view of project deletions whose cleanup is pending or stopped (admin-only in SecurityConfig). */
@RestController
@RequestMapping("/api/deletions")
public class DeletionController {
    private final DeletionWorkflow deletion;

    public DeletionController(DeletionWorkflow deletion) {
        this.deletion = deletion;
    }

    /** Unfinished deletions first, then the 20 most recent. */
    @GetMapping
    public List<Map<String, Object>> list() {
        return deletion.list();
    }

    @PostMapping("/{id}/retry")
    public Map<String, Object> retry(@PathVariable Long id, @AuthenticationPrincipal OAuth2User user) {
        return deletion.retryNow(id, Me.login(user));
    }
}
