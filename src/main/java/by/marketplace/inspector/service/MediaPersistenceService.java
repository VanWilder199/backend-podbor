package by.marketplace.inspector.service;

import by.marketplace.inspector.dto.MediaKind;

import java.util.UUID;

public interface MediaPersistenceService {
    void saveConfirmedMedia(UUID reportId, UUID sectionId, String s3Key, MediaKind kind, String status);
}
