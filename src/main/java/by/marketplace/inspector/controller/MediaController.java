package by.marketplace.inspector.controller;

import by.marketplace.inspector.TelegramUser;
import by.marketplace.inspector.dto.ConfirmUploadRequest;
import by.marketplace.inspector.dto.PresignedUrlRequest;
import by.marketplace.inspector.dto.PresignedUrlResponse;
import by.marketplace.inspector.service.InspectorService;
import by.marketplace.inspector.service.MediaService;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.UUID;

@RestController
@RequestMapping("/inspector/media")
public class MediaController {

    private final MediaService mediaService;
    private final InspectorService inspectorService;

    public MediaController(MediaService mediaService, InspectorService inspectorService) {
        this.mediaService = mediaService;
        this.inspectorService = inspectorService;
    }

    @PostMapping("/presigned-url/{reportId}")
    public ResponseEntity<PresignedUrlResponse> generatePresignedUrl(
            @PathVariable UUID reportId,
            @Valid @RequestBody PresignedUrlRequest request,
            @AuthenticationPrincipal TelegramUser telegramUser) {
        var inspector = inspectorService.findByTelegramId(telegramUser.id());

        return ResponseEntity.ok(mediaService.generatePresignateUrl(
                inspector.id(),
                reportId,
                request.sectionId(),
                request.fileName(),
                request.contentType()
        ));
    }

    @PostMapping("/confirm-upload/{reportId}")
    public ResponseEntity<Void> confirmUpload(
            @PathVariable UUID reportId,
            @Valid @RequestBody ConfirmUploadRequest request,
            @AuthenticationPrincipal TelegramUser telegramUser) {
        var inspector = inspectorService.findByTelegramId(telegramUser.id());

        mediaService.confirmUpload(
                inspector.id(),
                reportId,
                request.sectionId(),
                request.s3key(),
                request.kind()
        );
        return ResponseEntity.noContent().build();
    }
}
