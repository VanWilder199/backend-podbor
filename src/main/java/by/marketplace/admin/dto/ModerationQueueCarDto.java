package by.marketplace.admin.dto;

import io.swagger.v3.oas.annotations.media.Schema;

import java.util.UUID;

@Schema(requiredProperties = {"id", "vin", "make", "model"})
public record ModerationQueueCarDto(
        UUID id,
        String vin,
        String make,
        String model,
        Integer year
) {
}
