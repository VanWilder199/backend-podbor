package by.marketplace.inspector.dto;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;

public record RegisterInspectorRequest(
        @NotBlank String fullName,
        @NotBlank @Pattern(regexp = "^\\+375\\d{9}$") String phone,
        @NotBlank @Email String email
) {
}
