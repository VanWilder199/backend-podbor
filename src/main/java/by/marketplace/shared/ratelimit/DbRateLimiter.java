package by.marketplace.shared.ratelimit;

import by.marketplace.jooq.tables.records.RateLimitsRecord;
import by.marketplace.shared.exception.AppException;
import by.marketplace.shared.exception.ErrorCode;
import lombok.extern.slf4j.Slf4j;
import org.jooq.DSLContext;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;

import static by.marketplace.jooq.Tables.RATE_LIMITS;
import static org.springframework.transaction.annotation.Propagation.REQUIRES_NEW;

@Slf4j
@Component
public class DbRateLimiter {
    private final DSLContext dslContext;

    public DbRateLimiter(DSLContext dslContext) {
        this.dslContext = dslContext;
    }

    @Transactional(propagation = REQUIRES_NEW)
    public void tryConsume(String namespace, String key, int limit, int windowSeconds) {
        RateLimitsRecord record = dslContext.selectFrom(RATE_LIMITS)
                .where(RATE_LIMITS.NAMESPACE.eq(namespace))
                .and(RATE_LIMITS.KEY.eq(key))
                .forUpdate()
                .fetchOne();

        if (record == null) {
            dslContext.insertInto(RATE_LIMITS)
                    .set(RATE_LIMITS.NAMESPACE, namespace)
                    .set(RATE_LIMITS.KEY, key)
                    .set(RATE_LIMITS.COUNT, 1)
                    .set(RATE_LIMITS.WINDOW_START, OffsetDateTime.now())
                    .execute();

            log.debug("Rate limit bucket created: namespace={}, key={}", namespace, key);
            return;
        }

        OffsetDateTime windowExpiredAt = record.getWindowStart().plusSeconds(windowSeconds);

        if (windowExpiredAt.isBefore(OffsetDateTime.now())) {
            dslContext.update(RATE_LIMITS)
                    .set(RATE_LIMITS.COUNT, 1)
                    .where(RATE_LIMITS.NAMESPACE.eq(namespace))
                    .and(RATE_LIMITS.KEY.eq(key))
                    .execute();

            log.debug("Rate limit window expired, reset: namespace={}, key={}", namespace, key);
            return;
        }

        if (record.getCount() >= limit) {
            log.warn("Rate limit exceeded: namespace={}, key={}, count={}, limit={}",
                    namespace, key, record.getCount(), limit);
            throw new AppException(ErrorCode.RATE_LIMIT_EXCEEDED);
        }

        int updatedCount = record.getCount() + 1;

        dslContext.update(RATE_LIMITS)
                .set(RATE_LIMITS.COUNT, updatedCount)
                .where(RATE_LIMITS.NAMESPACE.eq(namespace))
                .and(RATE_LIMITS.KEY.eq(key))
                .execute();

        log.debug("Rate limit consumed: namespace={}, key={}, count={}, limit={}",
                namespace, key, updatedCount, limit);
    }

    @Transactional(propagation = REQUIRES_NEW)
    public void reset(String namespace, String key) {
        dslContext.deleteFrom(RATE_LIMITS)
                .where(RATE_LIMITS.NAMESPACE.eq(namespace))
                .and(RATE_LIMITS.KEY.eq(key))
                .execute();

        log.debug("Rate limit bucket reset: namespace={}, key={}", namespace, key);
    }
}