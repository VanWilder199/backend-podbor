# Telegram-авторизация подборщика + минимальная загрузка медиа

## Контекст

Продукт (`PROJECT_CONTEXT.md`) требует, чтобы подборщик работал через Telegram Web App: открыл бота → заполнил чек-лист → загрузил фото по секциям → загрузил видео обхода. Сейчас в коде есть только авторизация покупателя (OTP+JWT); пакета `inspector`, миграций для `inspectors`, Telegram-валидации и медиа-загрузки не существует вообще.

Пользовательский план из 5 пунктов (таблицы → ручки → Telegram-авторизация → фото → видео) при проверке имел два разрыва:
- **ручки перед авторизацией** оставляли `/inspector/**` временно открытым — переставляем: сначала HMAC-валидатор + фильтр + вторая `SecurityFilterChain`, потом контроллер.
- **фото/видео без report_id** — `report_media` физически ссылается на `reports.id` (и `report_sections.id`). Добавляем нулевой шаг: минимальный стаб `cars`+`reports`+`report_sections` без бизнес-логики (без парсинга av.by, без блокировки после продажи — это Block 5/7 позже).

Итоговый порядок: **Схема → Telegram-auth (validator → filter → 2-я цепочка) → InspectorService/Controller (register/me) → cars/reports-стаб → presigned-URL медиа (фото полностью, видео — только загрузка + `status='pending'`, без ffmpeg-воркера)**.

## Зафиксированные решения (обсуждены и подтверждены в диалоге)

1. Подпись `X-Telegram-Data` проверяется **на каждый запрос** к `/inspector/**` через отдельную `SecurityFilterChain` (а не один раз с обменом на свой JWT) — таков был явный выбор пользователя.
2. **Явная регистрация**: `TelegramAuthFilter` не создаёт запись в `inspectors` сам. Он только проверяет подпись и кладёт в `SecurityContext` "сырого" телеграм-пользователя (id/firstName/username), без обращения к БД. Существование записи `inspectors` проверяют сервисы: `POST /inspector/register` создаёт её, `GET /inspector/me` требует, чтобы она уже была.
3. **Без repository-слоя**: `DSLContext` инжектится прямо в сервисы (`InspectorService`, `CarService`, `ReportService`, `MediaService`). Отдельный класс-репозиторий — только если появится сложный переиспользуемый запрос. Жёсткое правило: `by.marketplace.jooq.*Record` не покидает сервис, наружу — только свои record/DTO.
4. `getCurrentInspector()`-подобной логики через `SecurityContextHolder` в сервисе не будет: контроллер достаёт principal через `@AuthenticationPrincipal`, передаёт данные сервису параметром. Это то же самое решение, что и для repository-слоя — сервис не завязан на Spring Security.
5. Загрузка фото — presigned PUT + `confirmUpload` с HEAD-проверкой, как в `IMPLEMENTATION_PLAN.md`. Видео — та же механика, но без `VideoProcessingWorker`/ffmpeg (это отдельный день, есть в `IMPLEMENTATION_PLAN.md` Блок 6).
6. Никакой проверки "принадлежит ли report этому inspector" на этом шаге — она требует полноценного `ReportService` (Block 7). Помечаю как явный TODO, не как забытый баг.

## Дополнительные решения, принятые по ходу

- **AWS SDK v1 → v2.** Сейчас в `build.gradle` заявлен `com.amazonaws:aws-java-sdk-s3` (EOL), но реально нигде не используется — S3-кода в проекте нет. Менять на `software.amazon.awssdk:s3` + `s3-presigner` сразу, миграционная стоимость нулевая. Это снимает долг, отмеченный в `PLAN_8H_PART2.md` (Приложение Б).
- **`telegram.bot-secret` убрать из `application.yml`.** По правильному алгоритму (см. `core.telegram.org/bots/webapps`) секретный ключ **вычисляется** из `bot-token` (`HMAC_SHA256(key="WebAppData", message=bot_token)`), отдельного "bot secret" в природе не существует — это путаница из `tech-stack-detailed.md`. Оставить только `bot-token` + добавить `max-age`.
- **`max-age` = 1 час, не 5 минут.** `initData` не обновляется сам во время открытой Web App-сессии, а заполнение чек-листа занимает 15–30 минут. 5 минут (как в `PLAN_8H_PART2.md`) означало бы случайные 401 в середине заполнения. Час — разумный компромисс между защитой от replay и реальной длительностью сессии; параметр легко поменять.
- **Principal фильтра = `TelegramUser` (id/firstName/username), не `inspectorId`.** Так `POST /inspector/register` и `GET /inspector/me` работают через один и тот же фильтр без специальных исключений для "путей без записи в БД".
- **Confirm для медиа принимает `kind` (`PHOTO`/`VIDEO`) явно в теле**, а не выводит его из `s3_key`/расширения — проще и не хрупко.

---

## Фаза A — Схема (Flyway)

### `V004__create_inspector_tables.sql`
```sql
CREATE TABLE inspector_companies (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    name VARCHAR NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE inspectors (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    telegram_user_id BIGINT NOT NULL,
    company_id UUID REFERENCES inspector_companies(id),
    full_name VARCHAR NOT NULL,
    phone VARCHAR,
    email CITEXT,
    status TEXT NOT NULL DEFAULT 'pending',
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE UNIQUE INDEX inspectors_telegram_user_id_idx ON inspectors (telegram_user_id);
```
`BIGINT` — Telegram user id уже сейчас превышает диапазон `INT` (32-бит) для части пользователей. Отдельный индекс не нужен сверх `UNIQUE` — Postgres создаёт его автоматически для `UNIQUE`, но он написан явно именованным, как в остальных миграциях проекта (см. `refresh_tokens_hash_idx` в `V002`).

### `V005__create_car_report_media_tables.sql` (минимальный стаб)
```sql
CREATE TABLE cars (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    vin VARCHAR,
    avby_listing_url VARCHAR,
    make VARCHAR,
    model VARCHAR,
    year INT,
    listing_status TEXT NOT NULL DEFAULT 'active',
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE UNIQUE INDEX cars_avby_listing_url_idx ON cars (avby_listing_url) WHERE avby_listing_url IS NOT NULL;

CREATE TABLE reports (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    car_id UUID NOT NULL REFERENCES cars(id),
    inspector_id UUID NOT NULL REFERENCES inspectors(id),
    version_no INT NOT NULL DEFAULT 1,
    status TEXT NOT NULL DEFAULT 'draft',
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE UNIQUE INDEX reports_car_inspector_idx ON reports (car_id, inspector_id);

CREATE TABLE report_sections (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    report_id UUID NOT NULL REFERENCES reports(id),
    section_key TEXT NOT NULL,
    order_no INT NOT NULL,
    summary TEXT
);

CREATE TABLE report_media (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    report_id UUID NOT NULL REFERENCES reports(id),
    section_id UUID REFERENCES report_sections(id),
    kind TEXT NOT NULL,
    s3_key VARCHAR NOT NULL,
    status TEXT NOT NULL,
    order_no INT NOT NULL DEFAULT 0,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
```
Без `price_byn`, `conclusion_text`, `paint_measurements` и т.д. — их добавит отдельная миграция вместе с реальным `ReportService` (Block 7). `reports_car_inspector_idx` — сразу `UNIQUE`, как советует `database-schema.md` — защита от гонки на двойном нажатии "создать отчёт" дешёвая уже сейчас, откладывать нет смысла.

**Проверка после фазы:** `./gradlew flywayMigrate generateJooq` — в `build/generated-sources/jooq/.../tables/` должны появиться `Inspectors`, `InspectorCompanies`, `Cars`, `Reports`, `ReportSections`, `ReportMedia`.

---

## Фаза B — Telegram HMAC-валидация

### `config/TelegramProperties.java`
```java
@Validated
@ConfigurationProperties(prefix = "telegram")
public record TelegramProperties(@NotBlank String botToken, @NotNull Duration maxAge) {}
```
Регистрация через `@ConfigurationPropertiesScan` на `Application`.

### `application.yml`
```yaml
telegram:
  bot-token: ${TELEGRAM_BOT_TOKEN:}
  max-age: 1h
```
(без `bot-secret`)

### `inspector/TelegramUser.java`
```java
public record TelegramUser(long id, String firstName, String username) {}
```

### `inspector/TelegramInitDataValidator.java`
```java
@Component
public class TelegramInitDataValidator {
    public TelegramUser validate(String initData); // throws AppException(TELEGRAM_AUTH_INVALID | TELEGRAM_AUTH_EXPIRED)
}
```
Алгоритм (проверен по официальной документации `core.telegram.org/bots/webapps`):
1. Парсим `initData` как query string, `URLDecoder.decode` каждое значение.
2. Убираем `hash`, оставшиеся пары сортируем по ключу, склеиваем `key=value` через `\n`.
3. `secretKey = HMAC_SHA256(key="WebAppData", message=botToken)`.
4. `computed = HMAC_SHA256(key=secretKey, message=dataCheckString)`, hex.
5. `MessageDigest.isEqual(computed, hash)` — не `equals`.
6. `auth_date` (Unix-секунды) не старше `maxAge` — иначе `TELEGRAM_AUTH_EXPIRED`.
7. `user` — JSON, парсим Jackson'ом в `TelegramUser`.

Тесты (`inspector/TelegramInitDataValidatorTest.java`, юнит, без Spring): валидная подпись, посчитанная тем же алгоритмом с `bot_token="test-token"` → проходит; протухший `auth_date` → `TELEGRAM_AUTH_EXPIRED`; испорченный `hash` → `TELEGRAM_AUTH_INVALID`. Golden-fixture из официальной документации не найден (недоступен из песочницы) — тест self-consistent, ловит регрессии, но не ошибку в понимании алгоритма — стоит явно отметить это ограничение в комментарии теста.

### `ErrorCode.java` — добавить
`TELEGRAM_AUTH_INVALID` (401), `TELEGRAM_AUTH_EXPIRED` (401), `INSPECTOR_NOT_FOUND` (404), `INSPECTOR_ALREADY_REGISTERED` (409).

### `inspector/TelegramAuthFilter.java`
`OncePerRequestFilter`, **без `@Component`** (тот же баг, что чинили в `JwtAuthFilter`, — не повторять):
```
1. читает X-Telegram-Data; пусто → chain.doFilter (не 401 руками — тот же аргумент, что в задаче 0.2(в) PLAN_8H_PART2.md)
2. validator.validate(header) → TelegramUser
   - AppException (невалидна/протухла) → лог на debug, SecurityContext не трогаем → chain.doFilter
3. валидна → Authentication(principal=TelegramUser, authorities=[ROLE_INSPECTOR])
4. chain.doFilter
```
БД не трогает вообще — про существование `inspectors`-записи знает только сервисный слой.

### `config/SecurityConfig.java`
```java
@Bean @Order(1)
SecurityFilterChain inspectorChain(HttpSecurity http, TelegramInitDataValidator validator) throws Exception {
    http.securityMatcher("/inspector/**")
        .csrf(AbstractHttpConfigurer::disable)
        .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
        .authorizeHttpRequests(auth -> auth.anyRequest().authenticated())
        .addFilterBefore(new TelegramAuthFilter(validator), UsernamePasswordAuthenticationFilter.class);
    return http.build();
}

@Bean @Order(2)
SecurityFilterChain defaultChain(HttpSecurity http, JwtService jwtService) throws Exception { /* текущая, без изменений в логике */ }
```
`@Order(1)` обязателен раньше цепочки без `securityMatcher` — иначе `defaultChain` (матчит всё) перехватит `/inspector/**` первой и Telegram-фильтр никогда не выполнится.

**Проверка после фазы:** без БД — curl с самодельной валидной подписью (`bot_token=test`, через профиль `local`) на любой `/inspector/**` эндпоинт (пока 404, т.к. контроллера ещё нет) не должен давать 401 из-за подписи; curl без заголовка на `/auth/**` — регрессия не задета.

---

## Фаза C — InspectorService + InspectorController

### `inspector/InspectorDto.java`
```java
public record InspectorDto(UUID id, long telegramUserId, String fullName, String phone, String email, String status) {}
```

### `inspector/InspectorService.java`
`DSLContext` напрямую (решение №3), никаких `*Record` наружу:
```java
Optional<InspectorDto> findByTelegramId(long telegramUserId);
InspectorDto register(TelegramUser telegramUser, RegisterInspectorRequest req);
  // INSERT ... ON CONFLICT (telegram_user_id) DO NOTHING RETURNING id
  // fetchOptional().isEmpty() → throw AppException(INSPECTOR_ALREADY_REGISTERED)
```

### `inspector/dto/RegisterInspectorRequest.java`
```java
public record RegisterInspectorRequest(@NotBlank String fullName, String phone, @Email String email) {}
```

### `inspector/InspectorController.java`
```java
@RestController @RequestMapping("/inspector") @RequiredArgsConstructor
class InspectorController {
    @PostMapping("/register")
    ResponseEntity<InspectorDto> register(@AuthenticationPrincipal TelegramUser user, @Valid @RequestBody RegisterInspectorRequest req);

    @GetMapping("/me")
    ResponseEntity<InspectorDto> me(@AuthenticationPrincipal TelegramUser user);
    // findByTelegramId(...).orElseThrow(() -> new AppException(INSPECTOR_NOT_FOUND))
}
```

**Проверка после фазы (нужен Postgres):** curl с валидной подписью → `POST /inspector/register` → 201; повтор той же подписью → 409; `GET /inspector/me` → 200 с тем же `id`; curl с испорченным `hash` на `/inspector/me` → 401.

---

## Фаза D — cars/reports стаб

### `car/CarService.java`
```java
UUID findOrCreateByUrl(String avbyListingUrl);
// INSERT ... ON CONFLICT (avby_listing_url) DO UPDATE SET avby_listing_url = excluded.avby_listing_url RETURNING id
// (тот же upsert-паттерн, что уже используется в OtpService)
```
Без Jsoup, без парсинга — это Block 5.

### `report/ReportService.java`
```java
UUID createReport(UUID inspectorId, UUID carId); // @Transactional
// INSERT INTO reports(...) + 7 INSERT INTO report_sections (SectionKey enum: EXTERIOR..DOCUMENTS)
```

### `inspector/InspectorController.java` — добавить
```java
@PostMapping("/reports")
ResponseEntity<Map<String, UUID>> createReport(@AuthenticationPrincipal TelegramUser user, @Valid @RequestBody CreateReportRequest req);
// req = { avbyUrl }
// findByTelegramId(user.id()).orElseThrow(INSPECTOR_NOT_FOUND) → carService.findOrCreateByUrl → reportService.createReport
```
Без проверки `status='verified'` — намеренно, отмечено как TODO в комментарии (это часть модерации подборщиков, Block 11).

**Проверка после фазы:** curl `POST /inspector/reports {"avbyUrl":"https://av.by/..."}` → 201 `{reportId: ...}`; в БД — 1 строка `reports` + 7 строк `report_sections`.

---

## Фаза E — Медиа (S3 presigned URL)

### `build.gradle`
Заменить:
```groovy
implementation "com.amazonaws:aws-java-sdk-s3:${awsSdkVersion}"
```
на
```groovy
implementation platform("software.amazon.awssdk:bom:${awsSdkV2Version}")
implementation "software.amazon.awssdk:s3"
implementation "software.amazon.awssdk:s3-presigner"
```

### `config/S3Properties.java`
```java
@ConfigurationProperties(prefix = "s3")
public record S3Properties(String endpoint, String bucket, String accessKey, String secretKey, String region, int presignedUrlTtlMinutes) {}
```
Без `@Validated`/`@NotBlank` пока — локально/в тестах S3-креды пустые, а строгая валидация уронит старт. Известный компромисс (симметрично проблеме `telegram.bot-token`, но она не решается в этой задаче, чтобы не тащить profile-специфичную валидацию).

### `config/S3Config.java`
```java
@Bean S3Client s3Client(S3Properties p); // endpointOverride, forcePathStyle(true), StaticCredentialsProvider
@Bean S3Presigner s3Presigner(S3Properties p);
```
`forcePathStyle(true)` — hoster.by требует path-style, как отмечено в `tech-stack-detailed.md`.

### `report/dto/PresignedUrlResponse.java` / `MediaKind.java`
```java
public enum MediaKind { PHOTO, VIDEO }
public record PresignedUrlResponse(String uploadUrl, String s3Key) {}
```

### `report/MediaService.java`
```java
PresignedUrlResponse generatePresignedUrl(UUID reportId, UUID sectionId, String filename, String contentType);
  // contentType ∈ {image/jpeg, image/png, video/mp4}, иначе AppException(UNSUPPORTED_MEDIA_TYPE)
  // key: sectionId != null ? reports/{reportId}/sections/{sectionId}/{filename} : reports/{reportId}/video/{filename}
  // S3Presigner.presignPutObject(..., ttl = presignedUrlTtlMinutes)

void confirmUpload(UUID reportId, String s3Key, MediaKind kind);
  // s3Client.headObject(...) — 404 → AppException(MEDIA_NOT_FOUND)
  // INSERT report_media: status = kind==PHOTO ? "uploaded" : "pending"
```
Ownership (принадлежит ли `reportId` вызывающему подборщику) не проверяется — тот же явный TODO, что и в Фазе D.

### `report/MediaController.java`
```java
@PostMapping("/inspector/reports/{reportId}/media/presigned-url")
@PostMapping("/inspector/reports/{reportId}/media/confirm")
```
Под `/inspector/**` — значит защищено уже существующей `inspectorChain`, без доп. работы с security.

**Проверка после фазы:** без реального S3 недоступного из sandbox — curl до `presigned-url` (вернёт URL, S3 не дёргается); `confirm` с несуществующим `s3Key` → 404. Полный PUT+HEAD цикл против реального hoster.by/MinIO — вне этой сессии, проверяется отдельно.

---

## Общая проверка по всем фазам

- `./gradlew compileJava compileTestJava` после каждой фазы (правило проекта).
- `./gradlew flywayMigrate generateJooq` после Фазы A.
- Новый `inspector/TelegramInitDataValidatorTest.java` — юнит, без Spring, гоняется всегда.
- Интеграционный тест `InspectorFlowTest extends AbstractIntegrationTest` (по образцу `AuthFlowTest`) — валидная подпись → register → me → создание report → presigned-url → confirm(video) → в БД `report_media.status='pending'`; отдельно — испорченный `hash` → 401 на `/inspector/me`.
- Регрессия: `/auth/**` (`AuthFlowTest`) не задета выбором `@Order` цепочек.
