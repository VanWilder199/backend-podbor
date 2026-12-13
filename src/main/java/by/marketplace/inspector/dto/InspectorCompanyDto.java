package by.marketplace.inspector.dto;

import io.swagger.v3.oas.annotations.media.Schema;

import java.util.UUID;

@Schema(requiredProperties = {"id", "name", "city"})
public record InspectorCompanyDto(
        UUID id,
        String name,
        String city,
        String logoUrl
) { }
