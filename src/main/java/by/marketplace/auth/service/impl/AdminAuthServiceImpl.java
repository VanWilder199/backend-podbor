package by.marketplace.auth.service.impl;

import by.marketplace.auth.dto.*;
import by.marketplace.auth.service.AdminAuthService;
import by.marketplace.auth.service.JwtService;
import by.marketplace.config.JwtProperties;
import by.marketplace.jooq.tables.records.AdminsRecord;
import by.marketplace.shared.exception.AppException;
import by.marketplace.shared.exception.ErrorCode;
import by.marketplace.shared.logging.LogMasks;
import by.marketplace.shared.logging.RequestLoggingFilter;
import by.marketplace.shared.ratelimit.DbRateLimiter;
import dev.samstevens.totp.code.CodeVerifier;
import dev.samstevens.totp.code.DefaultCodeGenerator;
import dev.samstevens.totp.code.DefaultCodeVerifier;
import dev.samstevens.totp.code.HashingAlgorithm;
import dev.samstevens.totp.qr.QrData;
import dev.samstevens.totp.secret.DefaultSecretGenerator;
import dev.samstevens.totp.secret.SecretGenerator;
import dev.samstevens.totp.time.SystemTimeProvider;
import lombok.extern.slf4j.Slf4j;
import org.jooq.DSLContext;
import org.slf4j.MDC;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

import java.util.UUID;

import static by.marketplace.jooq.Tables.ADMINS;

@Slf4j
@Service
public class AdminAuthServiceImpl implements AdminAuthService {
    private static final String RATE_LIMIT_NAMESPACE = "admin-login";
    private static final int LOGIN_ATTEMPTS_LIMIT = 5;
    private static final int IP_ATTEMPTS_LIMIT = 20;
    private static final int WINDOW_SECONDS = 900;

    private final DSLContext dsl;
    private final PasswordEncoder passwordEncoder;
    private final JwtService jwtService;
    private final DbRateLimiter dbRateLimiter;
    private final JwtProperties jwtProperties;
    private final CodeVerifier codeVerifier = buildVerifier();
    private final SecretGenerator secretGenerator = new DefaultSecretGenerator();

    public AdminAuthServiceImpl(DSLContext dsl, PasswordEncoder passwordEncoder, JwtService jwtService, DbRateLimiter dbRateLimiter, JwtProperties jwtProperties) {
        this.dsl = dsl;
        this.passwordEncoder = passwordEncoder;
        this.jwtService = jwtService;
        this.dbRateLimiter = dbRateLimiter;
        this.jwtProperties = jwtProperties;
    }

    @Override
    public AdminAuthResponse login(AdminLoginRequest req, String ip) {
        dbRateLimiter.tryConsume(RATE_LIMIT_NAMESPACE, req.email(), LOGIN_ATTEMPTS_LIMIT, WINDOW_SECONDS);
        dbRateLimiter.tryConsume(RATE_LIMIT_NAMESPACE, ip, IP_ATTEMPTS_LIMIT, WINDOW_SECONDS);

        AdminsRecord admin =  requireAdminByCredentials(req.email(), req.password());

        if (admin.getTotpSecret() == null) {
            log.warn("Admin login failed: TOTP not configured, adminId={}", admin.getId());
            throw new AppException(ErrorCode.ADMIN_TOTP_NOT_CONFIGURED);
        }

        if (!codeVerifier.isValidCode(admin.getTotpSecret(), req.totpCode())) {
            log.warn("Admin login failed: reason=bad_totp, adminId={}", admin.getId());
            throw new AppException(ErrorCode.ADMIN_TOTP_INVALID);
        }

        long expirationMinutes = jwtProperties.getAdminAccessTokenExpiration();
        String accessToken = jwtService.generateAccessToken(admin.getId(), admin.getEmail(), "ADMIN", expirationMinutes);

        log.info("Admin logged in: adminId={}, tokenTtlMinutes={}", admin.getId(), expirationMinutes);

        dbRateLimiter.reset(RATE_LIMIT_NAMESPACE, req.email());
        dbRateLimiter.reset(RATE_LIMIT_NAMESPACE, ip);

        return new AdminAuthResponse(accessToken, expirationMinutes * 60L);
    }

    @Override
    public AdminTotpSetupResponse setupTotp(AdminSetupTotpRequest req, String ip) {
        dbRateLimiter.tryConsume(RATE_LIMIT_NAMESPACE, req.email(), LOGIN_ATTEMPTS_LIMIT, WINDOW_SECONDS);
        dbRateLimiter.tryConsume(RATE_LIMIT_NAMESPACE, ip, IP_ATTEMPTS_LIMIT, WINDOW_SECONDS);

        AdminsRecord admin =  requireAdminByCredentials(req.email(), req.password());

        if (admin.getTotpSecret() != null) {
            log.warn("Admin TOTP already configured: adminId={}", admin.getId());
            throw new AppException(ErrorCode.ADMIN_TOTP_ALREADY_CONFIGURED);
        }

        String secret = secretGenerator.generate();
        dsl.update(ADMINS).set(ADMINS.TOTP_SECRET,secret).where(ADMINS.ID.eq(admin.getId())).execute();

        log.info("Admin TOTP configured: adminId={}", admin.getId());

        dbRateLimiter.reset(RATE_LIMIT_NAMESPACE, req.email());
        dbRateLimiter.reset(RATE_LIMIT_NAMESPACE, ip);

        return new AdminTotpSetupResponse(secret, buildOtpAuthUri(req.email(), secret));
    }

    @Override
    public AdminDto getCurrentAdmin(UUID adminId) {
        AdminsRecord admin = dsl.selectFrom(ADMINS)
                .where(ADMINS.ID.eq(adminId))
                .fetchOne();

        if (admin == null) {
            throw new AppException(ErrorCode.ADMIN_INVALID_CREDENTIALS);
        }
        return new AdminDto(admin.getId(), admin.getEmail());
    }

    private AdminsRecord requireAdminByCredentials(String email, String password) {
         AdminsRecord admin =  dsl.selectFrom(ADMINS)
                    .where(ADMINS.EMAIL.eq(email))
                    .fetchOne();
         if (admin == null || !passwordEncoder.matches(password, admin.getPasswordHash())) {
             log.warn("Admin login failed: reason=bad_credentials, email={}, remoteAddr={}",
                     LogMasks.email(email), MDC.get(RequestLoggingFilter.CLIENT_IP));
             throw new AppException(ErrorCode.ADMIN_INVALID_CREDENTIALS);
         }

        return admin;
    }

    private CodeVerifier buildVerifier() {
        DefaultCodeVerifier verifier =  new DefaultCodeVerifier(new DefaultCodeGenerator(), new SystemTimeProvider());
        verifier.setTimePeriod(30);
        verifier.setAllowedTimePeriodDiscrepancy(1);
        return verifier;
    }

    private String buildOtpAuthUri(String email, String secret) {
        QrData data = new QrData.Builder()
                .label(email)
                .issuer("Marketplace Admin")
                .secret(secret)
                .algorithm(HashingAlgorithm.SHA1)
                .digits(6)
                .period(30)
                .build();

        return data.getUri();
    }
}
