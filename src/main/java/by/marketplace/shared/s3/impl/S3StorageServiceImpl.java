package by.marketplace.shared.s3.impl;

import by.marketplace.config.S3Properties;
import by.marketplace.shared.exception.AppException;
import by.marketplace.shared.exception.ErrorCode;
import by.marketplace.shared.s3.S3StorageService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import software.amazon.awssdk.services.s3.model.S3Exception;

@Slf4j
@Service
public class S3StorageServiceImpl implements S3StorageService {
    private final S3Client s3Client;
    private final S3Properties s3Properties;

    public S3StorageServiceImpl(S3Client s3Client, S3Properties s3Properties) {
        this.s3Client = s3Client;
        this.s3Properties = s3Properties;
    }

    @Override
    public long headObject(String s3Key) {
        try {
            HeadObjectRequest headObjectRequest = HeadObjectRequest.builder()
                    .bucket(s3Properties.bucket())
                    .key(s3Key)
                    .build();

            long start = System.nanoTime();
            HeadObjectResponse headObjectResponse = s3Client.headObject(headObjectRequest);

            Long contentLength = headObjectResponse.contentLength();

            if (contentLength == null) {
                throw new AppException(ErrorCode.UNEXPECTED_ERROR, "S3 headObject returned no content-length");
            }

            log.debug("S3 headObject: s3Key={}, durationMs={}, contentLength={}", s3Key, (System.nanoTime() - start) / 1_000_000, contentLength);

            return contentLength;

        } catch (S3Exception e) {
            if (e.statusCode() == 404) {
                log.warn("S3 object missing: s3Key={}", s3Key);
                throw new AppException(ErrorCode.MEDIA_NOT_FOUND);
            }

            log.error("S3 headObject failed: s3Key={}, statusCode={}, awsErrorCode={}, awsRequestId={}",
                    s3Key, e.statusCode(),
                    e.awsErrorDetails() != null ? e.awsErrorDetails().errorCode() : null,
                    e.requestId(), e);

            throw new AppException(ErrorCode.UNEXPECTED_ERROR, "S3 headObject failed", e);
        } catch (SdkClientException e) {
            log.error("S3 headObject failed, S3 unavailable: s3Key={}", s3Key, e);
            throw new AppException(ErrorCode.UNEXPECTED_ERROR, "S3 headObject failed", e);
        }
    }
}
