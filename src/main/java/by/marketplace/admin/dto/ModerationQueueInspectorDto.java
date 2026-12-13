package by.marketplace.admin.dto;

import io.swagger.v3.oas.annotations.media.Schema;

import java.util.UUID;

@Schema(requiredProperties = {"id", "fullName", "status"})
public record ModerationQueueInspectorDto(
        UUID id,
        String fullName,
        String status
) {
}
