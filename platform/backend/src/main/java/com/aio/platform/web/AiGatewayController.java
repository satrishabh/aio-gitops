package com.aio.platform.web;

import com.aio.platform.ai.AiGatewayService;
import com.aio.platform.security.UserScope;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/** Platform-provided Claude for approved apps. See docs/architecture/AI-GATEWAY.md. */
@RestController
@RequestMapping("/api/ai")
public class AiGatewayController {
    private final AiGatewayService ai;

    public AiGatewayController(AiGatewayService ai) { this.ai = ai; }

    @GetMapping("/usage")
    public Map<String, Object> usage() {
        var a = ai.allowance(UserScope.subject());
        return Map.of("enabled", ai.enabled(), "used", a.used(), "limit", a.limit(), "remaining", a.remaining(), "resetsAt", a.resetsAt().toString(), "period", a.period());
    }

    @PostMapping("/messages")
    public AiGatewayService.Reply messages(@RequestBody AiGatewayService.Request req) {
        return ai.complete(UserScope.subject(), req);
    }

    @ExceptionHandler(AiGatewayService.AiException.class)
    public ResponseEntity<Map<String, String>> failed(AiGatewayService.AiException e) {
        return ResponseEntity.status(e.status).body(e.resetsAt == null ? Map.of("message", e.getMessage())
                : Map.of("message", e.getMessage(), "resetsAt", e.resetsAt.toString()));
    }
}
