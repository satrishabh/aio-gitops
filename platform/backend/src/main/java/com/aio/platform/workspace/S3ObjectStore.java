package com.aio.platform.workspace;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.ResponseBytes;
import software.amazon.awssdk.core.checksums.RequestChecksumCalculation;
import software.amazon.awssdk.core.checksums.ResponseChecksumValidation;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.core.sync.ResponseTransformer;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.S3Object;

/**
 * Any S3-compatible bucket. For OCI Object Storage use the endpoint
 * {@code https://<namespace>.compat.objectstorage.<region>.oraclecloud.com} with a Customer Secret Key.
 * Path-style addressing and checksums only where required keep it compatible with OCI and MinIO.
 */
public class S3ObjectStore implements ObjectStore {
    private final S3Client s3;
    private final String bucket;

    public S3ObjectStore(String endpoint, String region, String accessKey, String secretKey, String bucket) {
        var b = S3Client.builder()
                .region(Region.of(region == null || region.isBlank() ? "us-east-1" : region))
                .forcePathStyle(true)
                .requestChecksumCalculation(RequestChecksumCalculation.WHEN_REQUIRED)
                .responseChecksumValidation(ResponseChecksumValidation.WHEN_REQUIRED)
                .httpClient(UrlConnectionHttpClient.create());
        if (endpoint != null && !endpoint.isBlank()) b.endpointOverride(URI.create(endpoint));
        if (accessKey != null && !accessKey.isBlank())
            b.credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(accessKey, secretKey)));
        this.s3 = b.build();
        this.bucket = bucket;
    }

    @Override public Optional<byte[]> get(String key) {
        try {
            ResponseBytes<GetObjectResponse> r = s3.getObject(g -> g.bucket(bucket).key(key), ResponseTransformer.toBytes());
            return Optional.of(r.asByteArray());
        } catch (NoSuchKeyException e) {
            return Optional.empty();
        }
    }

    @Override public void put(String key, byte[] body, String contentType) {
        s3.putObject(p -> p.bucket(bucket).key(key).contentType(contentType), RequestBody.fromBytes(body));
    }

    @Override public List<Entry> list(String prefix) {
        List<Entry> out = new ArrayList<>();
        for (S3Object o : s3.listObjectsV2Paginator(l -> l.bucket(bucket).prefix(prefix)).contents())
            out.add(new Entry(o.key(), o.size(), o.lastModified()));
        return out;
    }

    @Override public void delete(String key) {
        s3.deleteObject(d -> d.bucket(bucket).key(key));
    }
}
