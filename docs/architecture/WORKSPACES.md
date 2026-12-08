# Workspaces: Sarvaikam data in a bucket

The Sarvaikam assistant keeps chats, apps and its knowledge graph in the browser. Signed in with an AIO account, it can
also keep a copy in AIO's object storage, so the user's work follows them to another browser or device. Without
sign-in, or when this is off, Sarvaikam still works on its own as before.

## API (per signed-in user)

| Call | What it does |
|---|---|
| `GET /api/workspace` | `{enabled, items: [{name, size, updatedAt}], usedBytes, limitBytes, maxDocBytes}` |
| `GET /api/workspace/{name}` | The JSON document, with its version in `ETag`. 404 if there is none. |
| `PUT /api/workspace/{name}` | Save a JSON document. `If-Match: <version>` replaces only that version; `If-None-Match: *` only creates. A mismatch is `412 {message, current}`. Returns `{version}` and `ETag`. |
| `DELETE /api/workspace/{name}` | Delete, optionally only `If-Match: <version>`. |

- Names: lowercase letters, digits and dashes, up to 40 characters. At most 32 documents per user.
- Limits: 5 MB per document, 50 MB per user by default (`AIO_WORKSPACE_MAX_DOC_BYTES`, `AIO_WORKSPACE_MAX_USER_BYTES`).
- Versions are the first 20 hex characters of the content's SHA-256, so two browsers can't overwrite each other
  without noticing.
- Every user can use it (admin, business and community tiers). It works with API tokens even in read-only token mode,
  because it touches nothing but that user's own documents.

## Storage

Objects are stored as `<prefix>/<first 32 hex of sha256(subject)>/<name>.json`, so the bucket listing never shows
user ids or emails. AIO doesn't read or index the contents. Sarvaikam never sends API keys: they stay in the browser.

Any S3-compatible store works (`S3ObjectStore`, AWS SDK v2 with path-style addressing).

### OCI Object Storage (the Oracle setup)

1. Create a **private** bucket, for example `aio-workspaces`, in the same tenancy as `aio-backups`. Turn on versioning
   if you want to recover overwritten documents.
2. Create a user or use an existing one that may only manage objects in that bucket, and give it a
   **Customer Secret Key** (Identity → Users → Customer secret keys). That key pair is the S3 access key and secret.
3. Set on the platform (secrets in a Kubernetes Secret, never in Git):

```
AIO_WORKSPACE_ENABLED=true
AIO_WORKSPACE_BUCKET=aio-workspaces
AIO_WORKSPACE_S3_ENDPOINT=https://<namespace>.compat.objectstorage.<region>.oraclecloud.com
AIO_WORKSPACE_S3_REGION=<region>            # e.g. ap-mumbai-1
AIO_WORKSPACE_S3_ACCESS_KEY=<customer secret key id>
AIO_WORKSPACE_S3_SECRET_KEY=<customer secret key>
```

With the Helm chart, the two `*_S3_ACCESS_KEY` / `*_S3_SECRET_KEY` values go in the `existingSecret`
(`aio-platform-runtime`); the chart refuses them under `config`. The rest go under `config`.

The namespace is the one used by the off-site backup (`oci os ns get`). For a browser app calling it, API tokens must
be on too (see API-TOKENS.md), with the app's origin in `AIO_API_TOKEN_ORIGINS`.

### Checking against a real store

`S3ObjectStoreIT` runs only when `WORKSPACE_IT_S3` is set, for example against a throwaway MinIO:

```
docker run -d --rm -p 9900:9000 -e MINIO_ROOT_USER=it -e MINIO_ROOT_PASSWORD=it-secret-123 minio/minio server /data
WORKSPACE_IT_S3=http://localhost:9900 mvn test -Dtest=S3ObjectStoreIT
```
