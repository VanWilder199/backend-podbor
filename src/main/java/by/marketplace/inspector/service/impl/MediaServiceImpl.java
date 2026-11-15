package by.marketplace.inspector.service.impl;

import by.marketplace.config.S3Properties;
import by.marketplace.inspector.dto.MediaKind;
import by.marketplace.inspector.dto.PresignedUrlResponse;
import by.marketplace.inspector.service.MediaPersistenceService;
import by.marketplace.inspector.service.MediaService;
import by.marketplace.shared.exception.AppException;
import by.marketplace.shared.exception.ErrorCode;
import by.marketplace.shared.s3.S3StorageService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;
import software.amazon.awssdk.services.s3.presigner.model.PresignedPutObjectRequest;
import software.amazon.awssdk.services.s3.presigner.model.PutObjectPresignRequest;

import java.time.Duration;
import java.util.Set;
import java.util.UUID;

@Slf4j
@Service
public class MediaServiceImpl  implements MediaService {

    public static final Set<String> ALLOWED_CONTENT_TYPES = Set.of(
            "image/png",
            "image/jpeg",
            "video/mp4"
    );

    private final S3Presigner s3Presigner;
    private final S3Properties s3Properties;
    private final S3StorageService s3StorageService;
    private final MediaPersistenceService mediaPersistenceService;

    public MediaServiceImpl(
            S3Presigner s3Presigner,
            S3Properties s3Properties,
            S3StorageService s3StorageService,
            MediaPersistenceService mediaPersistenceService
    ) {
        this.s3Presigner = s3Presigner;
        this.s3Properties = s3Properties;
        this.s3StorageService = s3StorageService;
        this.mediaPersistenceService = mediaPersistenceService;
    }

    @Override
    public PresignedUrlResponse generatePresignateUrl(
            UUID reportId,
            UUID sectionId,
            String fileName,
            String contentType
    ) {
        if (!ALLOWED_CONTENT_TYPES.contains(contentType)) {
             throw new AppException(ErrorCode.NOT_ALLOWDED_MEDIA_TYPE);
        }

        String s3Key = buildS3key(reportId, sectionId, fileName);

        PutObjectPresignRequest presignRequest = PutObjectPresignRequest.builder()
                .signatureDuration(Duration.ofMinutes(s3Properties.presignedUrlTtlMinutes()))
                .putObjectRequest(builder -> builder
                        .bucket(s3Properties.bucket())
                        .key(s3Key)
                        .contentType(contentType)
                ).build();

        PresignedPutObjectRequest presignedPutObjectRequest = s3Presigner.presignPutObject(presignRequest);
        String uploadUrl = presignedPutObjectRequest.url().toString();

        log.debug("Presigned PUT issued: reportId={}, sectionId={}, s3Key={}, contentType={}, ttlMinutes={}",
                reportId, sectionId, s3Key, contentType, s3Properties.presignedUrlTtlMinutes());

        return new PresignedUrlResponse(uploadUrl, s3Key);
    }

    @Override
    public void confirmUpload(UUID reportId, UUID sectionId, String s3Key, MediaKind kind) {
        s3StorageService.headObject(s3Key);

        String status = kind == MediaKind.PHOTO ? "uploaded" : "pending";

        mediaPersistenceService.saveConfirmedMedia(reportId, sectionId, s3Key, kind, status);

        log.info("Media confirmed: reportId={}, sectionId={}, kind={}, status={}, s3Key={}",
                reportId, sectionId, kind, status, s3Key);
    }


    private String buildS3key(UUID reportId, UUID sectionId, String fileName) {
        if (sectionId != null) {
            return  String.format(
                    "reports/%s/sections/%s/%s",
                    reportId, sectionId, fileName
            );
        } else  {
            return String.format(
                    "reports/%s/%s",
                    reportId, fileName
            );
        }
    }
}
