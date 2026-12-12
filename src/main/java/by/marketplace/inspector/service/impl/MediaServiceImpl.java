package by.marketplace.inspector.service.impl;

import by.marketplace.car.service.ReportGuard;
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
import java.util.Map;
import java.util.Set;
import java.util.UUID;

@Slf4j
@Service
public class MediaServiceImpl implements MediaService {

    public static final Set<String> ALLOWED_CONTENT_TYPES = Set.of(
            "image/png",
            "image/jpeg",
            "video/mp4"
    );

    public static final long MAX_PHOTO_SIZE_BYTES = 20L * 1024 * 1024; // 20 Mb
    public static final long MAX_VIDEO_SIZE_BYTES = 1024L * 1024 * 1024; // 1 Gb

    public static final Map<String, Set<String>> CONTENT_TYPE_EXTENSIONS = Map.of(
            "image/png", Set.of("png"),
            "image/jpeg", Set.of("jpg", "jpeg"),
            "video/mp4", Set.of("mp4")
    );

    private final S3Presigner s3Presigner;
    private final S3Properties s3Properties;
    private final S3StorageService s3StorageService;
    private final MediaPersistenceService mediaPersistenceService;
    private final ReportGuard reportGuard;

    public MediaServiceImpl(
            S3Presigner s3Presigner,
            S3Properties s3Properties,
            S3StorageService s3StorageService,
            MediaPersistenceService mediaPersistenceService,
            ReportGuard reportGuard
    ) {
        this.s3Presigner = s3Presigner;
        this.s3Properties = s3Properties;
        this.s3StorageService = s3StorageService;
        this.mediaPersistenceService = mediaPersistenceService;
        this.reportGuard = reportGuard;
    }

    @Override
    public PresignedUrlResponse generatePresignateUrl(
            UUID inspectorId,
            UUID reportId,
            UUID sectionId,
            String fileName,
            String contentType
    ) {
        reportGuard.requireEditable(reportId, inspectorId);

        if (sectionId != null) {
            reportGuard.requireSection(reportId, sectionId);
        }

        if (!ALLOWED_CONTENT_TYPES.contains(contentType)) {
            throw new AppException(ErrorCode.NOT_ALLOWDED_MEDIA_TYPE);
        }

        if (fileName.contains("/") || fileName.contains("\\") || fileName.contains("..")) {
            throw new AppException(ErrorCode.BAD_REQUEST);
        }

        String ext = fileName.substring(fileName.lastIndexOf('.') + 1).toLowerCase();

        if (!CONTENT_TYPE_EXTENSIONS.get(contentType).contains(ext)) {
            throw new AppException(ErrorCode.BAD_REQUEST);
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
    public void confirmUpload(UUID inspectorId, UUID reportId, UUID sectionId, String s3Key, MediaKind kind) {
        reportGuard.requireEditable(reportId, inspectorId);

        if (sectionId != null) {
            reportGuard.requireSection(reportId, sectionId);
        }

        requireKeyInPlace(reportId, sectionId, s3Key);

        long size = s3StorageService.headObject(s3Key);

        long limit = kind == MediaKind.PHOTO ? MAX_PHOTO_SIZE_BYTES : MAX_VIDEO_SIZE_BYTES;

        if (size > limit) {
            throw new AppException(ErrorCode.MEDIA_TOO_LARGE);
        }

        String status = kind == MediaKind.PHOTO ? "uploaded" : "pending";

        mediaPersistenceService.saveConfirmedMedia(reportId, sectionId, s3Key, kind, status);

        log.info("Media confirmed: reportId={}, sectionId={}, kind={}, status={}, s3Key={}",
                reportId, sectionId, kind, status, s3Key);
    }

    private void requireKeyInPlace(UUID reportId, UUID sectionId, String s3Key) {
        String prefix = keyPrefix(reportId, sectionId);

        if (!s3Key.startsWith(prefix)) {
            throw new AppException(ErrorCode.MEDIA_NOT_FOUND);
        }

        String rest = s3Key.substring(prefix.length());

        if (rest.isEmpty() || rest.contains("/")) {
            throw new AppException(ErrorCode.MEDIA_NOT_FOUND);
        }
    }

    private String keyPrefix(UUID reportId, UUID sectionId) {
        return sectionId == null
                ? "reports/" + reportId + "/"
                : "reports/" + reportId + "/sections/" + sectionId + "/";
    }

    private String buildS3key(UUID reportId, UUID sectionId, String fileName) {
        return keyPrefix(reportId, sectionId) + fileName;
    }
}
