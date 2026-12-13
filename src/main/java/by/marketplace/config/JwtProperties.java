package by.marketplace.config;

import io.jsonwebtoken.security.Keys;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;
import org.springframework.stereotype.Component;
import org.springframework.validation.annotation.Validated;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;

@Validated
@Component
@ConfigurationProperties(prefix = "jwt")
@Getter
@Setter
@Configuration
public class JwtProperties {
    @NotBlank
    @Size(min = 32, message = "jwt.secret must be at least 32 characters")
    private String secret;
    private int accessTokenExpiration;
    private int refreshTokenExpiration;
    private int adminAccessTokenExpiration;


    public SecretKey getSecretKey() {
        return Keys.hmacShaKeyFor(secret.getBytes(StandardCharsets.UTF_8));
             }

}
