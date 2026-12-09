package com.aio.platform.workspace;

import tools.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * Per-user workspaces for the Sarvaikam assistant (chats, apps, knowledge graph) kept in a bucket, so a user's
 * work follows their AIO account between browsers. Each document is JSON under
 * {@code <prefix>/<sha256(subject)>/<name>.json}: the bucket never sees the user's id in clear.
 * Versions are content hashes; a write may name the version it replaces, so two browsers can't overwrite
 * each other silently (412 instead). Off unless {@code AIO_WORKSPACE_ENABLED=true} and a bucket is set.
 */
@Service
public class WorkspaceService {
    public static final Pattern NAME = Pattern.compile("[a-z][a-z0-9-]{0,39}");
    public static final int MAX_DOCS = 32;

    public static class WorkspaceException extends RuntimeException {
        public final int status;
        public final String current;
        public WorkspaceException(int status, String message) { this(status, message, null); }
        public WorkspaceException(int status, String message, String current) { super(message); this.status = status; this.current = current; }
    }

    public record Doc(String name, byte[] body, String version) {}
    public record Item(String name, long size, Instant updatedAt) {}
    public record Summary(boolean enabled, List<Item> items, long usedBytes, long limitBytes, long maxDocBytes) {}

    private final ObjectStore store;
    private final String prefix;
    private final long maxDocBytes, maxUserBytes;
    private final ObjectMapper json = new ObjectMapper();
    private final Map<String, Object> locks = new ConcurrentHashMap<>();

    @Autowired
    public WorkspaceService(@Value("${app.workspace.enabled:false}") boolean enabled,
                            @Value("${app.workspace.s3.endpoint:}") String endpoint,
                            @Value("${app.workspace.s3.region:}") String region,
                            @Value("${app.workspace.s3.access-key:}") String accessKey,
                            @Value("${app.workspace.s3.secret-key:}") String secretKey,
                            @Value("${app.workspace.bucket:}") String bucket,
                            @Value("${app.workspace.prefix:sarvaikam}") String prefix,
                            @Value("${app.workspace.max-doc-bytes:5242880}") long maxDocBytes,
                            @Value("${app.workspace.max-user-bytes:52428800}") long maxUserBytes) {
        this(enabled && bucket != null && !bucket.isBlank() ? new S3ObjectStore(endpoint, region, accessKey, secretKey, bucket) : null,
                prefix, maxDocBytes, maxUserBytes);
    }

    WorkspaceService(ObjectStore store, String prefix, long maxDocBytes, long maxUserBytes) {
        this.store = store;
        this.prefix = prefix.replaceAll("/+$", "");
        this.maxDocBytes = maxDocBytes;
        this.maxUserBytes = maxUserBytes;
    }

    public boolean enabled() { return store != null; }

    public Summary summary(String subject) {
        if (!enabled()) return new Summary(false, List.of(), 0, maxUserBytes, maxDocBytes);
        List<Item> items = items(subject);
        return new Summary(true, items, items.stream().mapToLong(Item::size).sum(), maxUserBytes, maxDocBytes);
    }

    public Optional<Doc> get(String subject, String name) {
        String key = key(subject, name);
        return store.get(key).map(b -> new Doc(name, b, version(b)));
    }

    /**
     * Saves a document. {@code ifMatch}: the version this replaces ({@code *} = any existing one);
     * {@code ifNoneMatch = "*"}: only if there is none yet. Without either, the write always wins.
     */
    public String put(String subject, String name, byte[] body, String ifMatch, String ifNoneMatch) {
        String key = key(subject, name);
        if (body == null || body.length == 0) throw new WorkspaceException(400, "Empty document.");
        if (body.length > maxDocBytes) throw new WorkspaceException(413, "The document is larger than " + maxDocBytes / 1024 / 1024 + " MB.");
        try { json.readTree(body); } catch (Exception e) { throw new WorkspaceException(400, "The document must be JSON."); }
        synchronized (locks.computeIfAbsent(subject, k -> new Object())) {
            Optional<byte[]> now = store.get(key);
            String current = now.map(WorkspaceService::version).orElse(null);
            if ("*".equals(ifNoneMatch) && current != null) throw new WorkspaceException(412, "It already exists.", current);
            if (ifMatch != null && !ifMatch.isBlank() && (current == null || !("*".equals(ifMatch) || unquote(ifMatch).equals(current))))
                throw new WorkspaceException(412, "It was changed elsewhere since you last loaded it.", current);
            List<Item> items = items(subject);
            long others = items.stream().filter(i -> !i.name().equals(name)).mapToLong(Item::size).sum();
            if (others + body.length > maxUserBytes) throw new WorkspaceException(413, "Your workspace is full (" + maxUserBytes / 1024 / 1024 + " MB).");
            if (current == null && items.size() >= MAX_DOCS) throw new WorkspaceException(413, "At most " + MAX_DOCS + " documents.");
            store.put(key, body, "application/json");
            return version(body);
        }
    }

    public void delete(String subject, String name, String ifMatch) {
        String key = key(subject, name);
        synchronized (locks.computeIfAbsent(subject, k -> new Object())) {
            if (ifMatch != null && !ifMatch.isBlank() && !"*".equals(ifMatch)) {
                String current = store.get(key).map(WorkspaceService::version).orElse(null);
                if (!unquote(ifMatch).equals(current)) throw new WorkspaceException(412, "It was changed elsewhere since you last loaded it.", current);
            }
            store.delete(key);
        }
    }

    private List<Item> items(String subject) {
        String dir = dir(subject);
        return store.list(dir).stream()
                .filter(e -> e.key().endsWith(".json") && e.key().indexOf('/', dir.length()) < 0)
                .map(e -> new Item(e.key().substring(dir.length(), e.key().length() - 5), e.size(), e.modified()))
                .toList();
    }

    private String key(String subject, String name) {
        if (!enabled()) throw new WorkspaceException(404, "Workspaces aren't turned on for this AIO installation.");
        if (subject == null) throw new WorkspaceException(401, "Sign in first.");
        if (name == null || !NAME.matcher(name).matches()) throw new WorkspaceException(400, "Names are lowercase letters, digits and dashes.");
        return dir(subject) + name + ".json";
    }

    private String dir(String subject) { return prefix + "/" + sha256(subject).substring(0, 32) + "/"; }

    static String version(byte[] b) { return sha256(b).substring(0, 20); }
    private static String unquote(String v) { String s = v.strip(); if (s.startsWith("W/")) s = s.substring(2); return s.replace("\"", ""); }
    private static String sha256(String s) { return sha256(s.getBytes(StandardCharsets.UTF_8)); }
    private static String sha256(byte[] b) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(b)); }
        catch (Exception e) { throw new IllegalStateException(e); }
    }
}
