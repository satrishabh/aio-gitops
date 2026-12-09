package com.aio.platform.workspace;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/** The few bucket operations workspaces need, so tests can use a map and production any S3-compatible store. */
public interface ObjectStore {
    record Entry(String key, long size, Instant modified) {}

    Optional<byte[]> get(String key);
    void put(String key, byte[] body, String contentType);
    List<Entry> list(String prefix);
    void delete(String key);
}
