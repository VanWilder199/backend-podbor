package by.marketplace.admin.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.OffsetDateTime;
import java.util.UUID;

@Schema(requiredProperties = {"adminId", "email", "action", "createdAt"})
public record ModerationHistoryEntryDto(
        UUID adminId,
        String email,
        String action,
        String reason,
        OffsetDateTime createdAt

) {
}
