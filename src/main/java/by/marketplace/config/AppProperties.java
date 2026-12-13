package by.marketplace.config;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties(prefix = "app")
public record AppProperties(
@NotBlank
@Pattern(regexp = "^https?://\\S+$")
String frontendUrl,
@NotBlank
@Pattern(regexp = "^https?://\\S+$")
String apiPublicUrl
) {
    public AppProperties {
        frontendUrl = trimTrailingSlash(frontendUrl);
        apiPublicUrl = trimTrailingSlash(apiPublicUrl);
    }

    private static String trimTrailingSlash(String str) {
        return str != null && str.endsWith("/")  ? str.substring(0, (str.length() - 1)) : str;
    }
}
