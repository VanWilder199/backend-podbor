package by.marketplace.admin.dto;

import io.swagger.v3.oas.annotations.media.Schema;

import java.util.UUID;

@Schema(requiredProperties = {"id", "fullName", "phone", "email", "status"})
public record ModerationInspectorDto(
        UUID id,
        String fullName,
        String phone,
        String email,
        String status
) { }
