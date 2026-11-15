package by.marketplace.admin.dto;

import io.swagger.v3.oas.annotations.media.Schema;

import java.time.OffsetDateTime;
import java.util.UUID;

@Schema(requiredProperties = {"id", "versionNo", "priceByn", "submittedAt", "resubmitted"})
public record ModerationQueueReportDto(
        UUID id,
        int versionNo,
        long priceByn,
        OffsetDateTime submittedAt,
        boolean resubmitted
) {
}
