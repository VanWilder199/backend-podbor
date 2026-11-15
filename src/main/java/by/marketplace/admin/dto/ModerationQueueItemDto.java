package by.marketplace.admin.dto;

import io.swagger.v3.oas.annotations.media.Schema;

@Schema(requiredProperties = {"report", "car", "inspector"})
public record ModerationQueueItemDto(
        ModerationQueueReportDto report,
        ModerationQueueCarDto car,
        ModerationQueueInspectorDto inspector
) {
}
