---
name: auto-skill-s3-compatible-storage-verification
description: Verify S3-compatible storage (hoster.by, MinIO, etc.) compatibility before deploying presigned URLs — check endpoint, region, path-style vs virtual-hosted, and SigV4 support
source: auto-skill
extracted_at: '2026-09-27T07:02:13.219Z'
---

## Problem

AWS SDK v2 S3 client/presigner works with any S3-compatible storage (hoster.by, MinIO, DigitalOcean Spaces, etc.) — same code, different endpoint/credentials. But **configuration details often differ** between providers, and MinIO tests passing does NOT prove compatibility with production S3-compatible storage.

## Key differences to check

When switching from MinIO (dev) to a real S3-compatible provider (prod), verify these four dimensions:

### 1. Endpoint URL
Different providers use different hostnames. Example: hoster.by documentation uses `storage-1.s3hoster.by`, not `s3.hoster.by`.
- Check provider's documentation or support panel for the actual endpoint.
- Set via `s3.endpoint` property → `endpointOverride(URI.create(...))` in `S3Config`.

### 2. Path-style vs Virtual-hosted style
- **Path-style**: `https://s3.provider.com/bucket/key` — `forcePathStyle(true)` / `pathStyleAccessEnabled(true)`
- **Virtual-hosted**: `https://bucket.s3.provider.com/key` — `forcePathStyle(false)` / `pathStyleAccessEnabled(false)`

This is critical: presigned URLs embed the endpoint style. If the provider expects virtual-hosted but you use path-style, the presigned URL will point to the wrong host and fail.

### 3. Region
Some providers validate the region in SigV4 signatures. hoster.by docs explicitly warn: "other region values may cause authorization errors."
- Check provider docs for the accepted region value.
- Set via `s3.region` property → `Region.of(...)` in `S3Config`.

### 4. Signature version support
- Most S3-compatible providers support both SigV2 and SigV4.
- Presigned URLs use SigV4 by default with AWS SDK v2.
- If the provider only supports SigV2, you need different SDK configuration.

## Procedure

1. **Read provider documentation** — look for endpoint URL, region, access style, and signature version support.
2. **Compare with current config** — check `application.yml` (`s3.endpoint`, `s3.region`) and `S3Config` (`forcePathStyle`, `pathStyleAccessEnabled`).
3. **Verify via support panel** — if docs are unclear or rendered via JS, check the provider's admin panel or contact support for your specific plan.
4. **Smoke test against real storage** — presigned PUT → presigned GET → download by URL. Use `aws cli --endpoint-url` or a small Java class.
5. **Adjust config if needed** — only `application.yml` and `S3Config` need changes. Business logic code (presigned URL generation) stays the same.

## What stays the same

The presigned URL generation code is **provider-agnostic**:

```java
// Same code for PUT and GET — just swap the request type
GetObjectPresignRequest presignRequest = GetObjectPresignRequest.builder()
    .signatureDuration(Duration.ofMinutes(ttl))
    .getObjectRequest(b -> b.bucket(bucket).key(key))
    .build();
String url = s3Presigner.presignGetObject(presignRequest).url().toString();
```

The presigner bean (`S3Config`) handles endpoint, region, credentials, and path-style. The service code (`ReportAccessServiceImpl` / `MediaServiceImpl`) just calls `presignGetObject` or `presignPutObject` — it doesn't know or care which storage backend is behind the bean.

## What changes between providers

Only these configuration values (not business logic):
- `s3.endpoint` — the hostname
- `s3.region` — the region string
- `forcePathStyle` / `pathStyleAccessEnabled` — path vs virtual-hosted
- `s3.access-key` / `s3.secret-key` — credentials

## Testing caveat

MinIO tests prove the **mechanics** of presigned URLs (SDK usage, flow, timing) but do NOT prove **compatibility** with the production S3-compatible storage. Always do a live smoke test against the real provider before deploying.
