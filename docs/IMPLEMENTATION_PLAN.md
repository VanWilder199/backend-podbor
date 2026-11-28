# План реализации бэкенда — Маркетплейс автоотчётов

13 блоков · Java 21 · Spring Boot 3.5.7 · PostgreSQL · MVP

---

## Порядок реализации

| Спринт | Блок | Содержание |
|--------|------|------------|
| 1 | **0. Фундамент** | Flyway миграции (9 файлов, 20 таблиц), JOOQ кодогенерация, GlobalExceptionHandler, @ConfigurationProperties |
| 1 | **4. Уведомления** | UniSenderClient + NotificationService — нужен уже на этапе OTP |
| 1 | **10. Rate Limiting** | RateLimitConfig + ApiRateLimitFilter |
| 2 | **1. Auth покупателя** | OTP send/verify, JWT RS256 access+refresh, JwtAuthFilter |
| 2 | **2. Auth администратора** | Email + BCrypt + TOTP (2FA) → отдельный JWT |
| 2 | **3. Auth подборщика** | Telegram HMAC-SHA256 фильтр + InspectorService |
| 3 | **5. Авто + av.by** | AvByParser (Jsoup), CarService, report_requests |
| 3 | **6. Медиафайлы** | S3Config (hoster.by), presigned PUT URL, confirm, orphan cleanup, SKIP LOCKED очередь для видео |
| 4 | **7. Отчёты** | Создание, 7 секций, замеры ЛКП, блокировка после первой продажи, отправка на модерацию |
| 5 | **8. Модерация** | Очередь для admin, approve/revise/delete, уведомления всем ожидающим |
| 5 | **11. Admin панель** | Верификация подборщиков, управление payouts |
| 6 | **9. Платежи bePaid** | Создание платежа, вебхук + IdempotencyService, PayoutService, reconcile каждые 15 мин |
| 6 | **12. Просмотр отчёта** | Публичная страница по access token, presigned GET URL для медиа |
| 7 | **13. Тесты** | Testcontainers: OTP rate limit, блокировка редактирования, идемпотентность вебхука, дубли покупок |

---

## Блок 0. Фундамент

**Зависимости:** нет (стартовый блок)

### Flyway миграции

- `V001__create_extension_citext.sql` — расширение citext для case-insensitive email
- `V002__create_auth_tables.sql` — `users`, `otp_codes`, `otp_rate_limits`, `refresh_tokens`, `admins`
- `V003__create_inspector_tables.sql` — `inspector_companies`, `inspectors`
- `V004__create_car_tables.sql` — `cars`, `report_requests`
- `V005__create_report_tables.sql` — `reports`, `report_sections`, `section_items`, `report_media`, `paint_panels`, `paint_measurements`
- `V006__create_commerce_tables.sql` — `purchases`, `report_access_tokens`, `idempotency_keys`, `inspector_payouts`
- `V007__create_moderation_tables.sql` — `moderation_log`, `notifications`
- `V008__create_indexes.sql` — все 4 индекса из схемы + индексы FK
- `V009__seed_paint_panels.sql` — справочник панелей кузова (капот, крыша, двери, крылья и т.д.)

### JOOQ кодогенерация

Плагин `nu.studer.jooq` в `build.gradle`. Задача `jooqGenerate` зависит от `flywayMigrate` на Testcontainers. Генерированный код в `build/generated-sources/jooq` — не коммитится.

### Глобальная обработка ошибок

- `shared/exception/AppException.java` — runtime-исключение с `errorCode` и `httpStatus`
- `shared/exception/ErrorCode.java` — enum: `OTP_EXPIRED`, `OTP_INVALID`, `REPORT_LOCKED`, `DUPLICATE_PURCHASE`, ...
- `shared/exception/ErrorResponse.java` — DTO `{ error, message, traceId }`
- `shared/exception/GlobalExceptionHandler.java` — `@RestControllerAdvice`

### Конфиги

- `config/JooqConfig.java` — `DSLContext` бин
- `config/properties/JwtProperties.java`
- `config/properties/S3Properties.java`
- `config/properties/BePaidProperties.java`
- `config/properties/TelegramProperties.java`
- `config/properties/UnisenderProperties.java`

---

## Блок 1. Авторизация покупателей (OTP + JWT)

**Зависимости:** Блок 0

### Порядок реализации

1. `config/SecurityConfig.java` — CSRF off, `/auth/**` и `/webhooks/**` публичные, остальное Bearer JWT, добавить `JwtAuthFilter`
2. `auth/JwtService.java` — RS256, `issueAccessToken`, `issueRefreshToken` (хэш SHA-256 в БД), `validateAccessToken`, `rotateRefreshToken` (транзакционно)
3. `auth/JwtAuthFilter.java` — `OncePerRequestFilter`, кладёт `userId` + `role` в `SecurityContext`
4. `auth/OtpRateLimiter.java` — bucket4j без Redis, состояние в `otp_rate_limits`, `SELECT ... FOR UPDATE` для атомарности
5. `auth/OtpService.java` — `sendOtp` (rate limit → генерация → BCrypt хэш → INSERT → SMS), `verifyOtp` (проверка → consumed_at → upsert users)
6. `auth/AuthController.java`:
   - `POST /auth/otp/send`
   - `POST /auth/otp/verify` → `{ accessToken, refreshToken, expiresIn }`
   - `POST /auth/refresh`
7. `auth/dto/` — `SendOtpRequest`, `VerifyOtpRequest`, `RefreshRequest`, `AuthResponse`

---

## Блок 2. Авторизация администратора (email + TOTP)

**Зависимости:** Блок 0, Блок 1

- Добавить в `build.gradle`: `dev.samstevens.totp:totp`
- `auth/AdminAuthService.java` — email + BCrypt + TOTP RFC 6238 (окно ±30 сек) → JWT с `role=ADMIN`
- `auth/AdminAuthController.java`:
  - `POST /admin/auth/login`
  - `POST /admin/auth/setup-totp` — только если `totp_secret IS NULL`
- В `SecurityConfig.java` — отдельный `securityFilterChain` для `/admin/**` с проверкой роли ADMIN

---

## Блок 3. Авторизация подборщиков (Telegram HMAC)

**Зависимости:** Блок 0, Блок 1

- `inspector/TelegramAuthFilter.java` — `OncePerRequestFilter` для `/inspector/**`:
  - Читает `X-Telegram-Data` (initData из Telegram Web App)
  - `HMAC-SHA256(bot_secret_key, sorted_data_string)`
  - Проверяет `auth_date` не старше 5 минут (защита от replay)
  - Ищет `inspectors` по `telegram_user_id` → `SecurityContext` с ролью INSPECTOR
- `inspector/InspectorService.java` — `findByTelegramId`, `getInspectorOrThrow`, `getCurrentInspector`
- `inspector/InspectorController.java`:
  - `GET /inspector/me`
  - `GET /inspector/demand` — список `report_requests` сортировка по количеству ожидающих

---

## Блок 4. Уведомления

**Зависимости:** Блок 0

- `notification/UniSenderClient.java` — `RestClient` Spring Boot 3.2+:
  - `sendEmail(to, subject, htmlBody)`
  - `sendSms(to, message)`
  - Retry: 3 попытки, экспоненциальная задержка при 5xx
- `notification/NotificationService.java`:
  - `sendOtp(destination, channel, code)`
  - `sendReportPublished(email, reportId, accessToken)` — покупателю
  - `sendModerationResult(inspectorEmail, reportId, decision, reason)` — подборщику
  - `sendNewReportForReview(adminEmail, reportId)` — администратору
  - `sendReportPurchased(inspectorEmail, reportId, amount)` — подборщику
  - Каждая отправка: INSERT в `notifications`, ошибки → Sentry
- `notification/NotificationEvent.java` — enum типов событий

---

## Блок 5. Автомобили и парсинг av.by

**Зависимости:** Блок 0, Блок 1, Блок 3

- `car/AvByParser.java` — Jsoup:
  - `parse(url)` → `Jsoup.connect(url).userAgent("...").timeout(10000).get()`
  - Извлечение: `vin`, `make`, `model`, `year`, `mileage`, `price`, `listing_status`
  - CSS-селекторы в константах (при изменении av.by меняется в одном месте)
  - Ошибки: `CAR_LISTING_NOT_FOUND` (404), `PARSER_ERROR` с деталями в Sentry
- `car/CarService.java`:
  - `findOrCreateByUrl(avbyUrl)` — парсинг → поиск по `avby_listing_url` → INSERT если нет
  - `findByVin(vin)`
  - `createReportRequest(buyerId, carId, email)` — без дублей
- `car/CarController.java`:
  - `GET /cars/search?vin=...` — покупатель (JWT)
  - `POST /cars/{carId}/request` — покупатель оставляет запрос
- Отдельного `POST /cars/parse` нет (решение зафиксировано в `PLAN_AVBY_PARSER.md`, гоча №4): `findOrCreateByUrl` вызывается изнутри `POST /inspector/reports` (Блок 7) — там уже есть Telegram-авторизация подборщика, отдельный security-matcher не нужен.

---

## Блок 6. Медиафайлы (S3 + presigned URL)

**Зависимости:** Блок 0, Блок 3

- `config/S3Config.java`:
  - `AmazonS3ClientBuilder` с кастомным endpoint hoster.by
  - `withPathStyleAccessEnabled(true)` — hoster.by требует path-style

- `report/MediaService.java`:
  - `generatePresignedUrl(reportId, sectionId, filename, contentType, inspectorId)`:
    - Допустимые типы: `image/jpeg`, `image/png`, `video/mp4`
    - Лимиты: фото < 20MB, видео < 500MB
    - S3 ключ по паттерну из tech-stack-detailed.md
    - `GeneratePresignedUrlRequest` METHOD PUT, TTL 60 мин
  - `confirmUpload(s3Key, inspectorId)`:
    - HEAD запрос для валидации что файл реально загружен
    - INSERT в `report_media`: фото → `uploaded`, видео → `pending`
  - `cleanOrphanFiles()` — `@Scheduled(cron = "0 0 * * * *")`:
    - Объекты в S3 старше 24ч без записи в `report_media` → удалить

- `report/VideoProcessingWorker.java`:
  - `@Scheduled(fixedDelay = 5000)` — поллинг каждые 5 сек
  - SKIP LOCKED очередь (только внутри `@Transactional`):
    ```sql
    UPDATE report_media SET status='processing', worker_id=?, started_at=now()
    WHERE id=(SELECT id FROM report_media WHERE status='pending' AND kind='video'
              ORDER BY created_at FOR UPDATE SKIP LOCKED LIMIT 1) RETURNING *
    ```
  - `@Scheduled(fixedDelay = 900000)` — сброс зависших `processing` старше 15 мин → `pending`
  - `POST /internal/media/{id}/processed` — ffmpeg воркер сообщает о завершении → уведомить подборщика

---

## Блок 7. Отчёты — создание и редактирование

**Зависимости:** Блок 0, Блок 3, Блок 5, Блок 6

- `report/SectionKey.java` — enum: `EXTERIOR(1)`, `PAINT(2)`, `INTERIOR(3)`, `ENGINE(4)`, `SUSPENSION(5)`, `ELECTRICS(6)`, `DOCUMENTS(7)`

- `report/ReportService.java`:
  - `createReport(inspectorId, carId, priceKopecks)` → проверить UNIQUE → INSERT reports + 7 строк report_sections
  - `updateSection(reportId, sectionId, items, summary, inspectorId)`:
    - Проверить `status='draft'` и `inspector_id` совпадает
    - Проверить блокировку: `SELECT COUNT(*) FROM purchases WHERE report_id=? AND status='paid'`
    - Upsert section_items в транзакции
  - `updatePaintMeasurements(reportId, measurements, inspectorId)` — аналогично с блокировкой
  - `updateConclusion(reportId, conclusionText, stopFactors, inspectorId)`
  - `getReport(reportId, requesterId, role)` — полный граф (все joins)
  - `submitForModeration(reportId, inspectorId)`:
    - Валидация: все 7 секций заполнены, обязательные фото есть, видео `status='ready'`
    - UPDATE `status='pending_review'` → уведомить администратора

- `report/ReportController.java`:
  - `POST /inspector/reports` — принимает `{ avbyUrl }`, внутри вызывает `carService.findOrCreateByUrl` (Блок 5) перед созданием отчёта
  - `GET /inspector/reports/{id}`
  - `PUT /inspector/reports/{id}/sections/{sectionId}`
  - `PUT /inspector/reports/{id}/paint`
  - `PUT /inspector/reports/{id}/conclusion`
  - `POST /inspector/reports/{id}/submit`
  - `GET /reports?carId=...` — список опубликованных (JWT)
  - `POST /media/presigned-url`
  - `POST /media/confirm`

---

## Блок 8. Модерация

**Зависимости:** Блок 2, Блок 4, Блок 7

- `report/ModerationService.java`:
  - `getModerationQueue()` → `status='pending_review'`, сортировка по дате
  - `approve(reportId, adminId)` → `status='published'`, инкремент `version_no`, INSERT moderation_log, уведомить всех ожидающих из `report_requests` по `car_id`
  - `requestRevision(reportId, adminId, reasonText)` → `status='revision_required'`, уведомить подборщика
  - `delete(reportId, adminId, reasonText)` → soft delete `deleted_at=now()`, уведомить подборщика

- `report/ModerationController.java`:
  - `GET /admin/reports/queue`
  - `GET /admin/reports/{id}` — с историей из `moderation_log`
  - `POST /admin/reports/{id}/approve`
  - `POST /admin/reports/{id}/revise`
  - `DELETE /admin/reports/{id}`

---

## Блок 9. Платежи — bePaid

**Зависимости:** Блок 0, Блок 1, Блок 7

- `shared/IdempotencyService.java`:
  - `processIdempotent(key, payload, handler)`:
    - SELECT из `idempotency_keys` → если есть вернуть кешированный ответ
    - Если нет → `INSERT ... ON CONFLICT DO NOTHING` → handler → сохранить результат
    - Всё в одной транзакции (защита от гонки при параллельных вебхуках)

- `purchase/PurchaseService.java`:
  - `initiatePurchase(buyerId, reportId)`:
    - Проверить `status='published'`
    - Проверить UNIQUE: `purchases WHERE buyer_id=? AND report_id=? AND status IN ('pending','paid')`
    - INSERT `purchases` статус `pending`, скопировать `amount_byn` из отчёта (фиксация цены)
    - POST к bePaid API → вернуть `{ redirectUrl }`
  - `handleWebhook(payload, signature)`:
    - HMAC-SHA256 верификация подписи
    - `IdempotencyService.processIdempotent(bepaid_uid, ...)`
    - UPDATE `status='paid'`, `paid_at=now()`
    - `PayoutService.createPayout(purchaseId)`
    - `createAccessToken(purchaseId)` → отправить ссылку на email
  - `createAccessToken(purchaseId)` → random token, хэш SHA-256 в БД, TTL 30 дней

- `purchase/PayoutService.java`:
  - `createPayout(purchaseId)` → `fee = gross * 20%`, INSERT `inspector_payouts`, уведомить подборщика
  - `markAsPaid(payoutId, adminId)` → UPDATE `status='paid'`

- `purchase/BePaidWebhookController.java`:
  - `POST /webhooks/bepaid` — публичный, без JWT
  - Raw тело как `String` для HMAC верификации

- `purchase/BePaidReconcileService.java` — `@Scheduled(cron = "0 */15 * * * *")`:
  - `purchases WHERE status='pending' AND created_at < now() - 1 hour`
  - GET к bePaid API по каждому `purchase_id`
  - `paid` → применить webhook-флоу, `failed/expired` → UPDATE `status='failed'`

- `purchase/PurchaseController.java`:
  - `POST /purchases`
  - `GET /purchases` — история покупателя

---

## Блок 10. Rate Limiting

**Зависимости:** Блок 0, Блок 1

- `config/RateLimitConfig.java`:
  - `otpBandwidth` → `Bandwidth.classic(3, Refill.intervally(3, Duration.ofHours(1)))`
  - `apiBandwidth` → `Bandwidth.classic(60, Refill.greedy(60, Duration.ofMinutes(1)))`
  - Состояние OTP bucket в `otp_rate_limits` (не Redis)
- `auth/ApiRateLimitFilter.java` — rate limit по IP, `ConcurrentHashMap<String, Bucket>`, 429 + `Retry-After`

---

## Блок 11. Admin панель — дополнительные эндпоинты

**Зависимости:** Блок 2, Блок 8, Блок 9

- Расширить `inspector/InspectorService.java`:
  - `verifyInspector(inspectorId, adminId)` → `status='verified'` → уведомить
  - `banInspector(inspectorId, adminId, reason)` → `status='banned'` → уведомить
  - `listPendingInspectors()`
- Добавить в `inspector/InspectorController.java`:
  - `GET /admin/inspectors?status=pending`
  - `POST /admin/inspectors/{id}/verify`
  - `POST /admin/inspectors/{id}/ban`
- `purchase/PayoutController.java`:
  - `GET /admin/payouts?status=pending`
  - `POST /admin/payouts/{id}/pay`

---

## Блок 12. Просмотр отчёта покупателем

**Зависимости:** Блок 7, Блок 9

- `purchase/ReportAccessService.java`:
  - `getReportByToken(token)`:
    - SHA-256 хэш → поиск в `report_access_tokens`
    - Проверить `expires_at > now()` и `revoked_at IS NULL`
    - Вернуть полный граф через `ReportService.getReport(...)`
  - `generateViewUrl(s3Key)` — presigned GET URL, TTL 1 час
- В `PurchaseController.java` добавить:
  - `GET /reports/view?token=...` — публичный, возвращает `ReportDto` с presigned GET URL для каждого медиафайла

---

## Блок 13. Тесты

**Зависимости:** все предыдущие блоки

- `AbstractIntegrationTest.java` — `@SpringBootTest`, `@Testcontainers`, PostgreSQLContainer, Flyway автоматически
- Тесты по приоритету:
  - `AuthFlowTest` — OTP send → verify → JWT валиден → refresh работает
  - `OtpRateLimitTest` — 3 отправки → 4-я блокируется
  - `ReportEditLockTest` — создать → симулировать продажу → попытка редактирования → 409
  - `WebhookIdempotencyTest` — повторный вебхук с тем же ключом → обрабатывается ровно один раз
  - `PurchaseDuplicateTest` — купить один отчёт дважды → 409

---

## Граф зависимостей

```
Блок 0 (Фундамент)
│
├── Блок 1 (OTP + JWT)
│   └── Блок 2 (Admin TOTP)
│
├── Блок 3 (Telegram HMAC)
├── Блок 4 (Уведомления)
└── Блок 10 (Rate Limiting)

Блок 5 (Авто + av.by)   ← Блоки 0, 1, 3
Блок 6 (S3 + Медиа)     ← Блоки 0, 3
Блок 7 (Отчёты)         ← Блоки 0, 3, 5, 6
Блок 8 (Модерация)      ← Блоки 2, 4, 7
Блок 9 (Платежи)        ← Блоки 0, 1, 7
Блок 11 (Admin панель)  ← Блоки 2, 8, 9
Блок 12 (Просмотр)      ← Блоки 7, 9
Блок 13 (Тесты)         ← Все блоки
```

---

## Нетривиальные моменты

- **JOOQ кодогенерация** — Testcontainers в задаче Gradle, код в `build/`, не коммитится
- **RS256 ключи** — PEM с переносами строк → хранить base64-encoded в env, декодировать в `JwtProperties`
- **bePaid валюта** — код `BYR` (не BYN) в API, суммы в копейках
- **SKIP LOCKED** — только внутри `@Transactional`
- **Soft delete отчётов** — индекс `UNIQUE(car_id, inspector_id)` должен быть `WHERE deleted_at IS NULL`
- **Reconcile purchases** — без него покупатель закрывший WebView bePaid навсегда заблочен UNIQUE constraint
- **bePaid вебхуки** — читать тело как raw `String` до десериализации (нужно для HMAC)
- **Копирование цены** — `amount_byn` в `purchases` копируется из `reports.price_byn` в момент покупки (цена может измениться)
