package by.marketplace.inspector;

import by.marketplace.car.service.ReportGuard;
import by.marketplace.config.S3Properties;
import by.marketplace.inspector.dto.MediaKind;
import by.marketplace.inspector.service.MediaPersistenceService;
import by.marketplace.inspector.service.impl.MediaServiceImpl;
import by.marketplace.shared.exception.AppException;
import by.marketplace.shared.exception.ErrorCode;
import by.marketplace.shared.s3.S3StorageService;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.mockito.Mockito;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;

public class MediaServiceImplTest {

    private final S3Presigner s3Presigner = Mockito.mock(S3Presigner.class);
    private final S3Properties s3Properties = new S3Properties(
            "http://localhost:9000", "bucket", "key", "secret", "us-east-1", 60);
    private final S3StorageService s3StorageService = Mockito.mock(S3StorageService.class);
    private final MediaPersistenceService mediaPersistenceService = Mockito.mock(MediaPersistenceService.class);
    private final ReportGuard reportGuard = Mockito.mock(ReportGuard.class);

    private final MediaServiceImpl mediaService = new MediaServiceImpl(
            s3Presigner, s3Properties, s3StorageService, mediaPersistenceService, reportGuard);

    private final UUID inspectorId = UUID.randomUUID();
    private final UUID reportId = UUID.randomUUID();
    private final UUID sectionId = UUID.randomUUID();
    private final String s3Key = "reports/" + reportId + "/photo.jpg";
    private final String sectionKey = "reports/" + reportId + "/sections/" + sectionId + "/photo.jpg";

    @Test
    void confirmUpload_photo_checksObjectBeforePersistingUploaded() {
        mediaService.confirmUpload(inspectorId, reportId, sectionId, sectionKey, MediaKind.PHOTO);

        InOrder inOrder = Mockito.inOrder(s3StorageService, mediaPersistenceService);
        inOrder.verify(s3StorageService).headObject(sectionKey);
        inOrder.verify(mediaPersistenceService)
                .saveConfirmedMedia(reportId, sectionId, sectionKey, MediaKind.PHOTO, "uploaded");
    }

    @Test
    void confirmUpload_video_persistsPending() {
        mediaService.confirmUpload(inspectorId, reportId, null, s3Key, MediaKind.VIDEO);

        Mockito.verify(mediaPersistenceService)
                .saveConfirmedMedia(reportId, null, s3Key, MediaKind.VIDEO, "pending");
    }

    @Test
    void confirmUpload_whenObjectMissing_doesNotPersist() {
        Mockito.doThrow(new AppException(ErrorCode.MEDIA_NOT_FOUND))
                .when(s3StorageService).headObject(anyString());

        assertThatThrownBy(() -> mediaService.confirmUpload(inspectorId, reportId, sectionId, sectionKey, MediaKind.PHOTO))
                .isInstanceOf(AppException.class);

        Mockito.verifyNoInteractions(mediaPersistenceService);
    }

    @Test
    void confirmUpload_photoOverLimit_throws() {
        Mockito.when(s3StorageService.headObject(anyString()))
                .thenReturn(MediaServiceImpl.MAX_PHOTO_SIZE_BYTES + 1);

        assertThatThrownBy(() -> mediaService.confirmUpload(inspectorId, reportId, sectionId, sectionKey, MediaKind.PHOTO))
                .isInstanceOf(AppException.class);

        Mockito.verifyNoInteractions(mediaPersistenceService);
    }

    @Test
    void confirmUpload_videoOverLimit_throws() {
        Mockito.when(s3StorageService.headObject(anyString()))
                .thenReturn(MediaServiceImpl.MAX_VIDEO_SIZE_BYTES + 1);

        assertThatThrownBy(() -> mediaService.confirmUpload(inspectorId, reportId, null, s3Key, MediaKind.VIDEO))
                .isInstanceOf(AppException.class);

        Mockito.verifyNoInteractions(mediaPersistenceService);
    }

    @Test
    void confirmUpload_photoAtLimitBoundary_persists() {
        Mockito.when(s3StorageService.headObject(anyString()))
                .thenReturn(MediaServiceImpl.MAX_PHOTO_SIZE_BYTES);

        mediaService.confirmUpload(inspectorId, reportId, sectionId, sectionKey, MediaKind.PHOTO);

        Mockito.verify(mediaPersistenceService)
                .saveConfirmedMedia(reportId, sectionId, sectionKey, MediaKind.PHOTO, "uploaded");
    }

    @Test
    void confirmUpload_foreignReport_doesNotTouchS3() {
        Mockito.when(reportGuard.requireEditable(reportId, inspectorId))
                .thenThrow(new AppException(ErrorCode.REPORT_ACCESS_DENIED));

        assertThatThrownBy(() -> mediaService.confirmUpload(inspectorId, reportId, sectionId, sectionKey, MediaKind.PHOTO))
                .isInstanceOf(AppException.class);

        Mockito.verifyNoInteractions(s3StorageService, mediaPersistenceService);
    }

    @Test
    void confirmUpload_keyOfAnotherReport_doesNotTouchS3() {
        String foreignKey = "reports/" + UUID.randomUUID() + "/photo.jpg";

        assertThatThrownBy(() -> mediaService.confirmUpload(inspectorId, reportId, sectionId, foreignKey, MediaKind.PHOTO))
                .isInstanceOf(AppException.class);

        Mockito.verifyNoInteractions(s3StorageService, mediaPersistenceService);
    }

    @Test
    void confirmUpload_keyOfAnotherSection_doesNotTouchS3() {
        String anotherSectionKey = "reports/" + reportId + "/sections/" + UUID.randomUUID() + "/photo.jpg";

        assertThatThrownBy(() -> mediaService.confirmUpload(inspectorId, reportId, sectionId, anotherSectionKey, MediaKind.PHOTO))
                .isInstanceOf(AppException.class);

        Mockito.verifyNoInteractions(s3StorageService, mediaPersistenceService);
    }

    @Test
    void confirmUpload_globalKeyUnderSectionsPath_doesNotTouchS3() {
        assertThatThrownBy(() -> mediaService.confirmUpload(inspectorId, reportId, null, sectionKey, MediaKind.VIDEO))
                .isInstanceOf(AppException.class);

        Mockito.verifyNoInteractions(s3StorageService, mediaPersistenceService);
    }

    @Test
    void confirmUpload_globalKeyWithParentSegment_doesNotTouchS3() {
        String trickedKey = "reports/" + reportId + "/../sections/" + sectionId + "/photo.jpg";

        assertThatThrownBy(() -> mediaService.confirmUpload(inspectorId, reportId, null, trickedKey, MediaKind.VIDEO))
                .isInstanceOf(AppException.class);

        Mockito.verifyNoInteractions(s3StorageService, mediaPersistenceService);
    }

    @Test
    void generatePresignedUrl_fileNameWithPathSeparator_throws() {
        assertThatThrownBy(() -> mediaService.generatePresignateUrl(
                inspectorId, reportId, sectionId, "../evil.jpg", "image/jpeg"))
                .isInstanceOf(AppException.class);

        Mockito.verifyNoInteractions(s3Presigner);
    }

    @Test
    void generatePresignedUrl_extensionMismatch_throws() {
        // имя файла (.mp4) не соответствует content-type (image/jpeg)
        assertThatThrownBy(() -> mediaService.generatePresignateUrl(
                inspectorId, reportId, sectionId, "clip.mp4", "image/jpeg"))
                .isInstanceOf(AppException.class);

        Mockito.verifyNoInteractions(s3Presigner);
    }
}
