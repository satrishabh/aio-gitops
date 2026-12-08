package com.aio.platform.web;

import com.aio.platform.security.UserScope;
import com.aio.platform.workspace.WorkspaceService;
import java.util.HashMap;
import java.util.Map;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/** The signed-in user's own Sarvaikam workspace documents. See docs/architecture/WORKSPACES.md. */
@RestController
@RequestMapping("/api/workspace")
public class WorkspaceController {
    private final WorkspaceService workspaces;

    public WorkspaceController(WorkspaceService workspaces) { this.workspaces = workspaces; }

    @GetMapping
    public WorkspaceService.Summary list() { return workspaces.summary(UserScope.subject()); }

    @GetMapping("/{name}")
    public ResponseEntity<byte[]> get(@PathVariable String name) {
        return workspaces.get(UserScope.subject(), name)
                .map(d -> ResponseEntity.ok().eTag(d.version()).cacheControl(org.springframework.http.CacheControl.noStore())
                        .contentType(MediaType.APPLICATION_JSON).body(d.body()))
                .orElseThrow(() -> new WorkspaceService.WorkspaceException(404, "No such document."));
    }

    @PutMapping(value = "/{name}", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String, String>> put(@PathVariable String name, @RequestBody byte[] body,
                                                   @RequestHeader(value = HttpHeaders.IF_MATCH, required = false) String ifMatch,
                                                   @RequestHeader(value = HttpHeaders.IF_NONE_MATCH, required = false) String ifNoneMatch) {
        String v = workspaces.put(UserScope.subject(), name, body, ifMatch, ifNoneMatch);
        return ResponseEntity.ok().eTag(v).body(Map.of("version", v));
    }

    @DeleteMapping("/{name}")
    public ResponseEntity<Void> delete(@PathVariable String name, @RequestHeader(value = HttpHeaders.IF_MATCH, required = false) String ifMatch) {
        workspaces.delete(UserScope.subject(), name, ifMatch);
        return ResponseEntity.noContent().build();
    }

    @ExceptionHandler(WorkspaceService.WorkspaceException.class)
    public ResponseEntity<Map<String, String>> failed(WorkspaceService.WorkspaceException e) {
        Map<String, String> body = new HashMap<>(Map.of("message", e.getMessage()));
        if (e.current != null) body.put("current", e.current);
        return ResponseEntity.status(e.status).body(body);
    }
}
