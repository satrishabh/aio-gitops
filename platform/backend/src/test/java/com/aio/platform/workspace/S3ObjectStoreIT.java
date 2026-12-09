package com.aio.platform.workspace;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import static org.assertj.core.api.Assertions.*;

/**
 * Against a real S3-compatible store, only when WORKSPACE_IT_S3 is set, e.g. a throwaway MinIO:
 *   docker run -d --rm -p 9900:9000 -e MINIO_ROOT_USER=it -e MINIO_ROOT_PASSWORD=it-secret-123 minio/minio server /data
 *   WORKSPACE_IT_S3=http://localhost:9900 mvn test -Dtest=S3ObjectStoreIT
 */
@EnabledIfEnvironmentVariable(named = "WORKSPACE_IT_S3", matches = ".+")
class S3ObjectStoreIT {
    @Test void roundTripThroughTheService() {
        String url = System.getenv("WORKSPACE_IT_S3"), user = System.getenv().getOrDefault("WORKSPACE_IT_USER", "it"),
                pass = System.getenv().getOrDefault("WORKSPACE_IT_PASS", "it-secret-123"), bucket = "aio-workspaces-it";
        try (S3Client admin = S3Client.builder().endpointOverride(java.net.URI.create(url)).region(Region.US_EAST_1).forcePathStyle(true)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(user, pass))).build()) {
            try { admin.createBucket(b -> b.bucket(bucket)); } catch (software.amazon.awssdk.services.s3.model.BucketAlreadyOwnedByYouException ignored) {}
        }
        var store = new S3ObjectStore(url, "us-east-1", user, pass, bucket);
        var ws = new WorkspaceService(store, "sarvaikam", 1 << 20, 4 << 20);
        String v = ws.put("issuer|alice", "chats", "{\"hello\":\"bucket\"}".getBytes(StandardCharsets.UTF_8), null, null);
        assertThat(ws.get("issuer|alice", "chats")).get().satisfies(d -> {
            assertThat(new String(d.body(), StandardCharsets.UTF_8)).contains("bucket");
            assertThat(d.version()).isEqualTo(v);
        });
        assertThat(ws.summary("issuer|alice").items()).extracting(WorkspaceService.Item::name).contains("chats");
        assertThat(store.get("nope/missing.json")).isEmpty();
        ws.delete("issuer|alice", "chats", v);
        assertThat(ws.get("issuer|alice", "chats")).isEmpty();
    }
}
