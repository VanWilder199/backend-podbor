---
name: auto-skill-exception-cause-pattern
description: AppException with cause chain — log external errors at call site with context, propagate cause through AppException, level-based logging by HTTP status
source: auto-skill
extracted_at: '2026-09-27T12:10:00.000Z'
---

# Exception Cause Pattern

## Problem

Without `cause` in `AppException`, external errors are lost:
- `BePaidClient` catches `RestClientException` → throws `AppException(ErrorCode.BEPAID_REQUEST_FAILED)` → HTTP 502 body has no reason (timeout? network? bad response?).
- `MediaServiceImpl` catches `S3Exception` → passes `e.getMessage()` to logger → **stacktrace is lost**.

## Solution

### 1. Add cause constructor to AppException

```java
public AppException(ErrorCode errorCode, String message, Throwable cause) {
    super(message, cause);
    this.errorCode = errorCode;
}
```

### 2. Log external error at call site (where context exists)

```java
// BePaidClient.createCheckout
try {
    return restClient.post().uri("/ctp/api/checkouts").body(request).retrieve().body(...);
} catch (RestClientResponseException e) {
    log.error("bePaid createCheckout failed: purchaseId={}, amountByn={}, status={}",
            purchaseId, amountByn, e.getStatusCode(), e);  // e last = stacktrace
    throw new AppException(ErrorCode.BEPAID_REQUEST_FAILED, "bePaid createCheckout failed", e);
}
```

**Key rules:**
- Exception passed **last argument without `{}`** — Logback prints full stacktrace: `log.error("msg: {}", value, e);`
- Context fields (purchaseId, url, s3Key) help correlate error with request.
- HTTP status from `RestClientResponseException.getStatusCode()` included in log.

### 3. GlobalExceptionHandler — level by HTTP status

```java
if (status.is5xxServerError()) {
    if (ex.getCause() != null) {
        log.error("AppException: {} at {} (errorCode={})", msg, path, code, ex);
    } else {
        log.error("AppException: {} at {} (errorCode={})", msg, path, code);
    }
} else if (status == UNAUTHORIZED || status == FORBIDDEN) {
    log.warn("AppException: {} at {} (errorCode={})", msg, path, code);
} else {
    log.info("AppException: {} at {} (errorCode={})", msg, path, code);
}
```

**Why:**
- 502 from bePaid → ERROR (needs investigation)
- 404 REPORT_NOT_FOUND → INFO (normal API behavior)
- 403 FORBIDDEN → WARN (security-relevant)

Without this, all `AppException` logs at WARN — alerts fire on every 404, real 502s get buried.

### 4. S3Exception handling

```java
} catch (S3Exception e) {
    if (e.statusCode() == 404) {
        log.warn("Media confirm for missing object: reportId={}, s3Key={}", reportId, s3Key);
        throw new AppException(ErrorCode.MEDIA_NOT_FOUND);
    }
    log.error("Media confirm failed: reportId={}, s3Key={}, statusCode={}, awsErrorCode={}, awsRequestId={}",
            reportId, s3Key, e.statusCode(),
            e.awsErrorDetails() != null ? e.awsErrorDetails().errorCode() : null,
            e.requestId(), e);
    throw new AppException(ErrorCode.UNEXPECTED_ERROR, "Media confirm failed", e);
} catch (SdkClientException e) {
    log.error("Media confirm failed, S3 unavailable: reportId={}, s3Key={}", reportId, s3Key, e);
    throw new AppException(ErrorCode.UNEXPECTED_ERROR, "Media confirm failed", e);
}
```

`SdkClientException` is **not** a subclass of `S3Exception` — it covers network errors, timeouts, DNS failures. Must catch separately.

## Pattern summary

1. External call fails → log ERROR/WARN at call site with context + `e` as last arg
2. Wrap in `AppException` with cause: `new AppException(code, "msg", e)`
3. `GlobalExceptionHandler` logs at level based on `errorCode.getStatus()`
4. If `ex.getCause() != null`, include full stacktrace in log
