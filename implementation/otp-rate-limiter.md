# OTP Rate Limiter — реализация

**Блок 10 из [IMPLEMENTATION_PLAN.md](../docs/IMPLEMENTATION_PLAN.md)**

---

## Обзор

Rate limiter для защиты от SMS/Email-бомбинга. Ограничение: **3 отправки OTP в час** на один номер телефона или email.

### Почему такое решение

| Решение | Почему выбрано |
|---------|----------------|
| **Состояние в PostgreSQL** | MVP без лишних зависимостей (нет Redis) |
| **SELECT FOR UPDATE** | Блокировка строки предотвращает race condition при параллельных запросах |
| **Скользящее окно** | Нет проблемы на границах fixed window (можно было бы 6 запросов за 2 минуты) |
| **Явное исключение при лимите** | GlobalExceptionHandler вернёт 429 Too Many Requests |

---

## Схема таблицы

```sql
CREATE TABLE otp_rate_limits (
    id BIGSERIAL PRIMARY KEY,
    channel TEXT NOT NULL,
    destination TEXT NOT NULL UNIQUE,  -- естественный ключ
    send_count INT NOT NULL DEFAULT 0,
    window_start TIMESTAMPTZ NOT NULL,
    blocked_until TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

-- Индекс для быстрого поиска
CREATE INDEX idx_otp_rate_limits_destination ON otp_rate_limits(destination);
```

**Почему UNIQUE на destination:**
- Естественный ключ — один лимит на номер/email
- Защита от дубликатов при параллельном создании
- Не нужен `id` для логики, но оставляем для JOOQ

---

## Алгоритм работы

```
┌─────────────────────────────────────────────────────────────┐
│ 1. SELECT FOR UPDATE строки для destination                │
│    (блокировка строки до конца транзакции)                 │
└─────────────────────────────────────────────────────────────┘
                            │
                            ▼
                    ┌───────────────┐
                    │ Строка есть?  │
                    └───────────────┘
                       │         │
                      Нет        Да
                       │         │
                       ▼         ▼
            ┌─────────────────┐  ┌──────────────────────┐
            │ INSERT: count=1 │  │ Окно истекло?        │
            │ window_start=now│  │ (now > window_start  │
            └─────────────────┘  │  + 3600 сек)         │
                                 └──────────────────────┘
                                    │            │
                                   Да           Нет
                                    │            │
                                    ▼            ▼
                          ┌─────────────────┐  ┌──────────────┐
                          │ UPDATE: count=1 │  │ count >= 3?  │
                          │ window_start=now│  └──────────────┘
                          │ blocked_until=  │        │         │
                          └─────────────────┘       Нет        Да
                                    │               │         │
                                    ▼               ▼         ▼
                          ┌─────────────────┐  ┌─────────┐  ┌──────────┐
                          │ UPDATE: count++ │  │ RETURN  │  │ THROW    │
                          └─────────────────┘  └─────────┘  │ 429      │
                                                           └──────────┘
```

---

## Реализация (OtpRateLimiter.java)

```java
package by.marketplace.auth;

import by.marketplace.shared.exception.AppException;
import by.marketplace.shared.exception.ErrorCode;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.jooq.DSLContext;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;

import static by.marketplace.jooq.tables.OtpRateLimits.OTP_RATE_LIMITS;

/**
 * Rate limiter для отправки OTP кодов.
 *
 * Почему SELECT FOR UPDATE:
 * - Без блокировки два параллельных запроса могли бы одновременно прочитать
 *   send_count=2, инкрементировать до 3, и оба пройти лимит.
 * - FOR UPDATE блокирует строку до конца транзакции, второй запрос ждёт.
 *
 * Почему состояние в БД, а не Redis:
 * - MVP с минимальными зависимостями (только PostgreSQL)
 * - 3 запроса в час на пользователя — нагрузка минимальная
 * - Транзакционность гарантирована БД
 *
 * Почему скользящее окно, а не fixed window:
 * - Fixed window имеет проблему на границах: при лимите 3/час можно
 *   отправить 3 в 14:59 и 3 в 15:01 = 6 запросов за 2 минуты.
 * - Скользящее окно считает запросы за последние 3600 секунд от текущего момента.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class OtpRateLimiter {

    private final DSLContext dsl;

    private static final int MAX_REQUESTS = 3;
    private static final int WINDOW_SECONDS = 3600;

    /**
     * Проверяет лимит и инкрементирует счётчик отправки OTP.
     *
     * Алгоритм:
     * 1. SELECT FOR UPDATE строки rate limit для данного destination
     * 2. Если строки нет — создаём новую (первый запрос)
     * 3. Если окно истекло (now > window_start + 1 час) — сбрасываем счётчик
     * 4. Если счётчик >= лимита — выбрасываем AppException(OTP_RATE_LIMIT_EXCEEDED)
     * 5. Иначе инкрементируем send_count и обновляем окно
     *
     * @param destination телефон или email, на который отправляется OTP
     * @throws AppException с кодом OTP_RATE_LIMIT_EXCEEDED если лимит превышен
     */
    @Transactional
    public void tryConsume(String destination) {
        Instant now = Instant.now();

        // SELECT FOR UPDATE с типобезопасным JOOQ API
        var record = dsl
            .selectFrom(OTP_RATE_LIMITS)
            .where(OTP_RATE_LIMITS.DESTINATION.eq(destination))
            .forUpdate()
            .fetchOne();

        if (record == null) {
            // Первый запрос — создаём новую запись
            log.info("Creating new rate limit record for destination={}", destination);
            dsl.insertInto(OTP_RATE_LIMITS)
                .set(OTP_RATE_LIMITS.DESTINATION, destination)
                .set(OTP_RATE_LIMITS.CHANNEL, "sms")
                .set(OTP_RATE_LIMITS.SEND_COUNT, 1)
                .set(OTP_RATE_LIMITS.WINDOW_START, now)
                .execute();
            return;
        }

        Instant currentWindowStart = record.getWindowStart();
        int sendCount = record.getSendCount();
        Instant blockedUntil = record.getBlockedUntil();

        // Проверка явной блокировки
        if (blockedUntil != null && now.isBefore(blockedUntil)) {
            log.warn("Destination {} is blocked until {}", destination, blockedUntil);
            throw new AppException(
                ErrorCode.OTP_RATE_LIMIT_EXCEEDED,
                "Too many OTP requests. Try again after " + blockedUntil
            );
        }

        // Проверка: истекло ли окно
        Instant windowStart = now.minusSeconds(WINDOW_SECONDS);
        if (currentWindowStart.isBefore(windowStart)) {
            log.info("Window expired for destination={}, resetting counter", destination);
            dsl.update(OTP_RATE_LIMITS)
                .set(OTP_RATE_LIMITS.SEND_COUNT, 1)
                .set(OTP_RATE_LIMITS.WINDOW_START, now)
                .set(OTP_RATE_LIMITS.BLOCKED_UNTIL, null)
                .where(OTP_RATE_LIMITS.DESTINATION.eq(destination))
                .execute();
            return;
        }

        // Проверка лимита
        if (sendCount >= MAX_REQUESTS) {
            Instant blockUntil = currentWindowStart.plusSeconds(WINDOW_SECONDS);
            log.warn("Rate limit exceeded for destination={}: {} requests in window",
                     destination, sendCount);

            dsl.update(OTP_RATE_LIMITS)
                .set(OTP_RATE_LIMITS.BLOCKED_UNTIL, blockUntil)
                .where(OTP_RATE_LIMITS.DESTINATION.eq(destination))
                .execute();

            throw new AppException(
                ErrorCode.OTP_RATE_LIMIT_EXCEEDED,
                "Too many OTP requests. Maximum " + MAX_REQUESTS +
                " requests allowed per " + WINDOW_SECONDS + " seconds"
            );
        }

        // Инкремент счётчика
        log.debug("Incrementing send_count for destination={} (was {})", destination, sendCount);
        dsl.update(OTP_RATE_LIMITS)
            .set(OTP_RATE_LIMITS.SEND_COUNT, sendCount + 1)
            .where(OTP_RATE_LIMITS.DESTINATION.eq(destination))
            .execute();
    }

    /**
     * Быстрая проверка: превышен ли лимит без инкремента.
     * Используется в контроллере для предварительной проверки.
     *
     * @param destination телефон или email
     * @return true если лимит превышен, false если можно отправлять
     */
    public boolean isRateLimited(String destination) {
        Instant now = Instant.now();
        Instant windowStart = now.minusSeconds(WINDOW_SECONDS);

        var record = dsl
            .selectFrom(OTP_RATE_LIMITS)
            .where(OTP_RATE_LIMITS.DESTINATION.eq(destination))
            .fetchOne();

        if (record == null) {
            return false;
        }

        Instant currentWindowStart = record.getWindowStart();
        Integer sendCount = record.getSendCount();
        Instant blockedUntil = record.getBlockedUntil();

        if (blockedUntil != null && now.isBefore(blockedUntil)) {
            return true;
        }

        if (currentWindowStart.isBefore(windowStart)) {
            return false;
        }

        return sendCount != null && sendCount >= MAX_REQUESTS;
    }

    /**
     * Сбрасывает лимит для destination (например, после успешной верификации).
     * Опционально: можно не сбрасывать, чтобы защитить от частых запросов
     * даже после успешного ввода кода.
     *
     * @param destination телефон или email
     */
    @Transactional
    public void reset(String destination) {
        log.debug("Resetting rate limit for destination={}", destination);
        dsl.deleteFrom(OTP_RATE_LIMITS)
            .where(OTP_RATE_LIMITS.DESTINATION.eq(destination))
            .execute();
    }
}
```

---

## Типобезопасный JOOQ синтаксис

После генерации JOOQ создаст классы в `build/generated-sources/jooq/by/marketplace/jooq/`:

| Класс | Назначение |
|-------|------------|
| `tables.OtpRateLimits` | Класс таблицы с метаданными |
| `tables.records.OtpRateLimitsRecord` | Класс записи с геттерами/сеттерами |
| `Keys` | Внешние ключи |
| `Indexes` | Индексы |

### Импорт в коде

```java
import static by.marketplace.jooq.tables.OtpRateLimits.OTP_RATE_LIMITS;
```

### Сравнение синтаксиса

| Динамический (строки) | Типобезопасный (классы) |
|-----------------------|-------------------------|
| `dsl.table("otp_rate_limits")` | `OTP_RATE_LIMITS` |
| `dsl.field("destination")` | `OTP_RATE_LIMITS.DESTINATION` |
| `record.get("window_start", Instant.class)` | `record.getWindowStart()` |
| `record.get("send_count", Integer.class)` | `record.getSendCount()` |

**Преимущества типобезопасного подхода:**

1. **Compile-time проверка** — переименование колонки сломает сборку
2. **Нет магических строк** — всё в константах
3. **Автодополнение в IDE** — `record.get...` покажет все поля
4. **Типобезопасность** — нельзя передать String вместо Instant

---

## Required: ErrorCode

Добавь в `src/main/java/by/marketplace/shared/exception/ErrorCode.java`:

```java
OTP_RATE_LIMIT_EXCEEDED("OTP_RATE_LIMIT_EXCEEDED", "Too many OTP requests", 429),
```

---

## Интеграция с AuthController

```java
@PostMapping("/otp/send")
public ResponseEntity<Void> sendOtp(@RequestBody SendOtpRequest request) {
    // Быстрая проверка без транзакции
    if (otpRateLimiter.isRateLimited(request.destination())) {
        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).build();
    }
    
    try {
        otpService.sendOtp(request.destination(), request.channel());
        return ResponseEntity.ok().build();
    } catch (AppException e) {
        if (e.getErrorCode() == ErrorCode.OTP_RATE_LIMIT_EXCEEDED) {
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).build();
        }
        throw e;
    }
}
```

---

## Тестовые сценарии

```java
@SpringBootTest
@Testcontainers
class OtpRateLimiterTest {

    @Autowired private OtpRateLimiter rateLimiter;
    @Autowired private DSLContext dsl;

    @Test
    void firstRequest_shouldCreateRecordAndAllow() {
        // WHEN
        assertDoesNotThrow(() -> rateLimiter.tryConsume("+375291234567"));
        
        // THEN
        var record = dsl.selectFrom(OTP_RATE_LIMITS)
            .where(OTP_RATE_LIMITS.DESTINATION.eq("+375291234567"))
            .fetchOne();
        assertThat(record.getSendCount()).isEqualTo(1);
    }

    @Test
    void threeRequests_shouldAllPass() {
        // WHEN
        rateLimiter.tryConsume("+375291234567");
        rateLimiter.tryConsume("+375291234567");
        rateLimiter.tryConsume("+375291234567");
        
        // THEN
        assertThat(rateLimiter.isRateLimited("+375291234567")).isTrue();
    }

    @Test
    void fourthRequest_shouldThrow429() {
        // GIVEN
        rateLimiter.tryConsume("+375291234567");
        rateLimiter.tryConsume("+375291234567");
        rateLimiter.tryConsume("+375291234567");
        
        // WHEN + THEN
        AppException ex = assertThrows(AppException.class, 
            () -> rateLimiter.tryConsume("+375291234567"));
        assertThat(ex.getErrorCode()).isEqualTo(ErrorCode.OTP_RATE_LIMIT_EXCEEDED);
    }

    @Test
    void afterWindowExpired_shouldResetCounter() throws Exception {
        // GIVEN
        rateLimiter.tryConsume("+375291234567");
        rateLimiter.tryConsume("+375291234567");
        rateLimiter.tryConsume("+375291234567");
        
        // WHEN: искусственно сдвигаем окно на 1 час назад
        dsl.update(OTP_RATE_LIMITS)
            .set(OTP_RATE_LIMITS.WINDOW_START, Instant.now().minusSeconds(3601))
            .where(OTP_RATE_LIMITS.DESTINATION.eq("+375291234567"))
            .execute();
        
        // THEN
        assertDoesNotThrow(() -> rateLimiter.tryConsume("+375291234567"));
    }
}
```

---

## Альтернативные подходы (почему не выбраны)

| Подход | Проблема |
|--------|----------|
| **Redis + bucket4j** | Лишняя зависимость для MVP, сложность деплоя |
| **In-memory ConcurrentHashMap** | Не работает в кластере, сброс при рестарте |
| **Fixed window (по минутам/часам)** | Проблема на границах: 3 в 14:59 + 3 в 15:01 = 6 за 2 мин |
| **Token bucket** | Избыточен для простого "3 в час", сложнее реализовать |
| **Без SELECT FOR UPDATE** | Race condition: два запроса пройдут лимит одновременно |

---

## Команды

```bash
# Сгенерировать JOOQ классы после миграции
./gradlew jooqGenerateMain

# Проверить сгенерированные классы
ls build/generated-sources/jooq/by/marketplace/jooq/tables/

# Запустить тесты
./gradlew test --tests OtpRateLimiterTest
```

---

## Ссылки

- [Блок 10 в IMPLEMENTATION_PLAN.md](../docs/IMPLEMENTATION_PLAN.md#блок-10-rate-limiting)
- [Схема БД](../database-schema.md#auth)
- [V002 миграция](../src/main/resources/db/migration/V002_create_auth_tables.sql)
