package com.aio.platform.workspace;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class WorkspaceServiceTest {
    /** A bucket in a map. */
    static class MapStore implements ObjectStore {
        final TreeMap<String, byte[]> objects = new TreeMap<>();
        public Optional<byte[]> get(String key) { return Optional.ofNullable(objects.get(key)); }
        public void put(String key, byte[] body, String contentType) { objects.put(key, body); }
        public List<Entry> list(String prefix) {
            return objects.entrySet().stream().filter(e -> e.getKey().startsWith(prefix))
                    .map(e -> new Entry(e.getKey(), e.getValue().length, Instant.EPOCH)).toList();
        }
        public void delete(String key) { objects.remove(key); }
    }

    final MapStore bucket = new MapStore();
    final WorkspaceService ws = new WorkspaceService(bucket, "sarvaikam/", 1_000, 2_000);
    static byte[] j(String s) { return s.getBytes(StandardCharsets.UTF_8); }
    static int status(Throwable t) { return ((WorkspaceService.WorkspaceException) t).status; }

    @Test void savesAndLoadsPerUserUnderAHashedFolder() {
        String v = ws.put("issuer|alice", "chats", j("{\"a\":1}"), null, null);
        assertThat(ws.get("issuer|alice", "chats")).get().satisfies(d -> {
            assertThat(new String(d.body(), StandardCharsets.UTF_8)).isEqualTo("{\"a\":1}");
            assertThat(d.version()).isEqualTo(v);
        });
        assertThat(ws.get("issuer|bob", "chats")).isEmpty();                       // users never see each other's
        assertThat(bucket.objects.firstKey()).matches("sarvaikam/[0-9a-f]{32}/chats\\.json").doesNotContain("alice");
        assertThat(ws.summary("issuer|alice").items()).extracting(WorkspaceService.Item::name).containsExactly("chats");
        assertThat(ws.summary("issuer|alice").usedBytes()).isEqualTo(7);
    }

    @Test void twoBrowsersCantOverwriteEachOtherSilently() {
        String v1 = ws.put("alice", "apps", j("[1]"), null, "*");
        assertThatThrownBy(() -> ws.put("alice", "apps", j("[2]"), null, "*")).satisfies(t -> assertThat(status(t)).isEqualTo(412));
        String v2 = ws.put("alice", "apps", j("[2]"), "\"" + v1 + "\"", null);      // quoted ETag accepted
        assertThatThrownBy(() -> ws.put("alice", "apps", j("[3]"), v1, null))       // stale version
                .isInstanceOfSatisfying(WorkspaceService.WorkspaceException.class, e -> {
                    assertThat(e.status).isEqualTo(412);
                    assertThat(e.current).isEqualTo(v2);
                });
        assertThatThrownBy(() -> ws.delete("alice", "apps", v1)).satisfies(t -> assertThat(status(t)).isEqualTo(412));
        ws.delete("alice", "apps", v2);
        assertThat(ws.get("alice", "apps")).isEmpty();
    }

    @Test void rejectsBadNamesNonJsonAndOversizedDocuments() {
        for (String bad : List.of("../x", "Chats", "a/b", "", "x".repeat(41)))
            assertThatThrownBy(() -> ws.put("alice", bad, j("{}"), null, null)).satisfies(t -> assertThat(status(t)).isEqualTo(400));
        assertThatThrownBy(() -> ws.put("alice", "chats", j("not json"), null, null)).satisfies(t -> assertThat(status(t)).isEqualTo(400));
        assertThatThrownBy(() -> ws.put("alice", "chats", j("[\"" + "x".repeat(1_000) + "\"]"), null, null)).satisfies(t -> assertThat(status(t)).isEqualTo(413));
        ws.put("alice", "a", j("[\"" + "x".repeat(900) + "\"]"), null, null);
        ws.put("alice", "b", j("[\"" + "x".repeat(900) + "\"]"), null, null);
        assertThatThrownBy(() -> ws.put("alice", "c", j("[\"" + "x".repeat(900) + "\"]"), null, null)).satisfies(t -> assertThat(status(t)).isEqualTo(413));
        ws.put("alice", "b", j("[\"" + "y".repeat(900) + "\"]"), null, null);      // replacing counts only once
        assertThat(bucket.objects).hasSize(2);
    }

    @Test void offWithoutABucket() {
        var off = new WorkspaceService(null, "sarvaikam", 1_000, 2_000);
        assertThat(off.summary("alice").enabled()).isFalse();
        assertThatThrownBy(() -> off.put("alice", "chats", j("{}"), null, null)).satisfies(t -> assertThat(status(t)).isEqualTo(404));
    }
}
