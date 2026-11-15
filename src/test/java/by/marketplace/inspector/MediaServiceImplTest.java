package by.marketplace.inspector;

import by.marketplace.config.S3Properties;
import by.marketplace.inspector.dto.MediaKind;
import by.marketplace.inspector.service.MediaPersistenceService;
import by.marketplace.inspector.service.impl.MediaServiceImpl;
import by.marketplace.shared.exception.AppException;
import by.marketplace.shared.exception.ErrorCode;
import by.marketplace.shared.s3.S3StorageService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.mockito.Mockito;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;

public class MediaServiceImplTest {

    private final S3Presigner s3Presigner = Mockito.mock(S3Presigner.class);
    private final S3Properties s3Properties = new S3Properties(
            "http://localhost:9000", "bucket", "key", "secret", "us-east-1", 60);
    private final S3StorageService s3StorageService = Mockito.mock(S3StorageService.class);
    private final MediaPersistenceService mediaPersistenceService = Mockito.mock(MediaPersistenceService.class);

    private final MediaServiceImpl mediaService = new MediaServiceImpl(
            s3Presigner, s3Properties, s3StorageService, mediaPersistenceService);

    private final UUID reportId = UUID.randomUUID();
    private final UUID sectionId = UUID.randomUUID();
    private final String s3Key = "reports/" + reportId + "/photo.jpg";

    @Test
    void confirmUpload_photo_checksObjectBeforePersistingUploaded() {
        mediaService.confirmUpload(reportId, sectionId, s3Key, MediaKind.PHOTO);

        InOrder inOrder = Mockito.inOrder(s3StorageService, mediaPersistenceService);
        inOrder.verify(s3StorageService).headObject(s3Key);
        inOrder.verify(mediaPersistenceService)
                .saveConfirmedMedia(reportId, sectionId, s3Key, MediaKind.PHOTO, "uploaded");
    }

    @Test
    void confirmUpload_video_persistsPending() {
        mediaService.confirmUpload(reportId, null, s3Key, MediaKind.VIDEO);

        Mockito.verify(mediaPersistenceService)
                .saveConfirmedMedia(reportId, null, s3Key, MediaKind.VIDEO, "pending");
    }

    @Test
    void confirmUpload_whenObjectMissing_doesNotPersist() {
        Mockito.doThrow(new AppException(ErrorCode.MEDIA_NOT_FOUND))
                .when(s3StorageService).headObject(anyString());

        assertThatThrownBy(() -> mediaService.confirmUpload(reportId, sectionId, s3Key, MediaKind.PHOTO))
                .isInstanceOf(AppException.class);

        Mockito.verifyNoInteractions(mediaPersistenceService);
    }
}
