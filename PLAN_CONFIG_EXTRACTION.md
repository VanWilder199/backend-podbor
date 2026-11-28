# Вынос хардкода в конфигурацию (`@ConfigurationProperties`, профили, динамические настройки)

## Контекст

Проект дорос до момента, когда часть «магических чисел» и строк в коде мешает выкатке: `BePaidClient` шлёт bePaid `notification_url` на `http://localhost:8080`, комиссия 20% зашита формулой `* 80 / 100`, лимит OTP и TTL токенов — `private static final`. Поменять что-то из этого можно только пересборкой и деплоем.

Что уже есть:
- 4 record/класса настроек в `config/`: `JwtProperties` (мутабельный класс с `@Component` + `@Configuration`), `S3Properties`, `BePaidProperties`, `TelegramProperties` (единственный с `@Validated`), плюс пустой `AppProperties()` (в рабочей копии, `git status: AM`).
- Регистрация разнобойная. Три record'а плюс `AppProperties` перечислены в `@EnableConfigurationProperties` в `Application.java:14-19`, а `JwtProperties` поднимается как `@Component` (`JwtProperties.java:13-17`).
- `PLAN_REPORT_VIEW.md` (Блок 12) уже планирует `AppProperties(String baseUrl)` и его использование в `PurchaseServiceImpl`. **Этот план не дублирует, а расширяет его**: сигнатуру `baseUrl()` сохраняем, чтобы код Блока 12 не пришлось переписывать.
- `PLAN_FINAL_CHECKLIST.md` уже отмечает часть проблем: 2.1 (нет `@EnableScheduling`), 3.1 (JWT-секрет в yml), 3.6 (`BePaidClient` на localhost), 5 (профиль `prod`). Здесь они сведены в одну систему.

Цель этого плана — **не** «вынести всё». Выносим то, что реально может меняться между окружениями или по решению бизнеса. Протокольные константы и инварианты схемы БД остаются в коде, и для каждой такой константы указано, почему.

---

## Гочи, найденные при разборе текущего кода

1. **`bepaid.test-mode` объявлен, но не используется: в `BePaidClient.java:25` стоит литерал `true`.** Это поле `test` из `BePaidCheckoutRequest.Checkout(transactionType, test, ...)`. В проде **все платежи уйдут в тестовом режиме**, настоящие деньги не спишутся, а отчёт при этом «продастся». Это самый опасный хардкод в проекте.
2. **`jwt.refresh-token-expiration: 43200` (минуты, то есть 30 дней) задан в yml, но код его игнорирует.** `JwtServiceImpl.java:36` содержит `private int refreshTokenExpiration = 72;`, а это **часы**. Refresh-токен живёт 3 дня вместо 30. По `tech-stack-detailed.md:95` правильное значение — 30 дней. Поле `JwtProperties.refreshTokenExpiration` не читается никем.
3. **`app.base-url` есть в yml, но не читается** (это уже гоча №5 в `PLAN_REPORT_VIEW.md`). Кроме `BePaidClient.java:27-31` тот же хост неявно зашит в `https://checkout.bepaid.by`. Этот адрес встречается **дважды**: `BePaidConfig.java:14` (API) и `PurchaseServiceImpl.java:115` (страница оплаты).
4. **`PurchaseServiceImpl` читает `bepaid.shop-id`/`bepaid.secret-key` через `@Value` (`:59-60`), хотя рядом есть `BePaidProperties`.** Выходит два источника одной настройки, и `@Value` не валидируется.
5. **Мёртвые ключи в yml/env.** `unisender.api-key` (`application.yml:33-34`) и `sentry.*` (`:42-44`) никто не читает, зависимости Sentry нет. `bepaid.webhook-secret` не используется осознанно (`PLAN_BEPAID.md`, п. 2). В `env.example` лежат `JWT_PRIVATE_KEY`/`JWT_PUBLIC_KEY` (под RS256, которого нет, код на HS256) и `TELEGRAM_BOT_SECRET` (нигде не используется). При этом нужных `JWT_SECRET`, `APP_BASE_URL`, `BEPAID_TEST_MODE` в `env.example` нет.
6. **Интеграционные тесты не активируют профиль.** `AbstractIntegrationTest` не ставит `@ActiveProfiles`, поэтому работает на голом `application.yml`. `application-test.yml` читается вручную и только ради S3 (`AbstractIntegrationTest.java:30-44`). Следствие: если убрать JWT-секрет из `application.yml` (гоча 3.1 чек-листа), **упадут все интеграционные тесты**. Секрет нужно добавить в `@TestPropertySource` рядом с уже существующим `telegram.bot-token=test-token`.
7. **Всё, что висит на main-классе, попадает и в slice-тесты.** `@WebMvcTest` (`AuthControllerTest`, профиль `test`) использует `Application` как конфигурацию, поэтому `@EnableConfigurationProperties` оттуда применяется и в срезе. Именно из-за этого в `application-test.yml` прописаны `telegram.bot-token` и весь блок `s3`. Каждый новый `@Validated` record с обязательным полем без дефолта в `application.yml` сломает `AuthControllerTest`, пока значение не добавят в `application-test.yml`. То же случится, если повесить `@EnableScheduling` на `Application`.
8. **`JwtServiceTest` создаёт `JwtProperties` через сеттеры** (`JwtServiceTest.java:36-38`). После перевода в record тест придётся поправить на конструктор. Это ожидаемо, но учти в том же шаге.
9. **`@Scheduled` сейчас мёртв** (чек-лист 2.1). Добавив `@EnableScheduling`, мы впервые запустим оба джоба, в том числе на машине разработчика и **посреди интеграционных тестов**. Поэтому включение и выключение планировщика делается одним шагом (раздел «Шедулеры»).
10. **Длина OTP связана с аннотацией.** Код генерируется как `"%06d"` из `nextInt(1_000_000)` (`OtpService.java:44`), а проверяется через `@Size(min = 6, max = 6)` (`VerifyOtpRequest.java:14`). В параметры аннотаций нельзя подставить значение из конфига, так что «вынести длину OTP» честно не получится без переписывания валидации. Решение — №7.
11. **Валюта связана со схемой.** Колонки называются `amount_byn`/`price_byn` (`V009__create_commerce_tables.sql`). Можно вынести `"BYN"` из `BePaidClient.java:34` в конфиг, но смена значения на `USD` сделала бы данные в БД ложью. Решение — №8.
12. **SSRF в парсере.** `AvByParser.parse(url)` делает `Jsoup.connect(url)` (`AvByParser.java:32`) по **любому** URL из запроса, а в `RegisterCarReportRequest` есть только `@NotBlank`. Подборщик может заставить сервер сходить на `http://169.254.169.254/...` или во внутреннюю сеть. Это не совсем хардкод, но исправление естественно ложится в `AvByProperties.allowedHosts`.
13. **Cron без часового пояса.** `PayoutBatchScheduler` (`"0 0 0 1 * ?"`) срабатывает в полночь по часовому поясу JVM. В Docker-контейнере это обычно UTC, то есть 03:00 по Минску, и граница месяца для батча «плывёт». Нужен явный `zone`.

---

## Зафиксированные решения

1. **Один record на модуль или предметную область, префикс совпадает с корнем yml.** Корни `jwt`, `s3`, `bepaid`, `telegram`, `app` не переименовываем, иначе поломаем env-переменные и тесты. Новые корни: `otp`, `payout`, `purchase`, `media`, `avby`, `admin.totp`, `app.scheduling`.
2. **Регистрация через `@ConfigurationPropertiesScan("by.marketplace.config")`** вместо ручного списка в `@EnableConfigurationProperties`. Новый record подхватывается сам, список в `Application.java` больше не забывают обновить. `JwtProperties` теряет `@Component`/`@Configuration`: record'ы и `@Component` вместе не используют, иначе бин регистрируется двумя путями.
   *Альтернатива, о которой стоит знать:* повесить `@ConfigurationPropertiesScan` не на `Application`, а на отдельный `config/PropertiesConfig` (`@Configuration`). Тогда `@WebMvcTest` его не подхватит (гоча №7), и в `application-test.yml` не придётся дублировать значения. Для MVP подходит любой вариант. Если выберешь второй, проверь, что `AuthControllerTest` зелёный и после удаления `telegram`/`s3` из `application-test.yml`.
3. **Дефолты живут в `application.yml`, а не в `@DefaultValue`.** Один файл, в котором видно все значения. Дефолт равен **текущему хардкоду**, поэтому поведение при выносе не меняется и существующие тесты (`80000L` в `PurchaseFlowTest:162`, три запроса в `OtpRateLimitTest`) остаются зелёными. Исключение: уже существующий `@DefaultValue("true") boolean testMode` в `BePaidProperties`. Это «безопасный» дефолт (случайно не спишем деньги), его оставляем.
4. **Время хранится как `java.time.Duration`, размеры как `org.springframework.util.unit.DataSize`.** В yml это выглядит как `5m`, `1h`, `30d`, `20MB`, и больше не нужно гадать, в минутах поле или в часах (гоча №2 — ровно такая ошибка). Для **существующих** int-ключей `jwt.*` (в минутах) используем `@DurationUnit(ChronoUnit.MINUTES)`. Тогда старое значение `15` без суффикса читается как 15 минут, а не 15 мс, и yml/env можно не трогать.
5. **Секреты: в `application.yml` пусто (`${ENV:}`), валидация `@NotBlank` на record.** Если prod стартует без env, приложение **падает при старте** с понятным сообщением, а не при первом логине. Dev-значения лежат только в `application-local.yml`, тестовые — в `@TestPropertySource`/`application-test.yml`.
6. **Реально динамическими в MVP делаем только три бизнес-параметра**: комиссию платформы, флаг «продажи включены» и лимит OTP-запросов. Они хранятся в таблице `app_settings` в БД как переопределения поверх yml-дефолтов. Остальное статично, меняется через env и рестарт. Разбор вариантов — в разделе «Динамические настройки». Этот этап делается **после** статического выноса и опционален для первого релиза.
7. **Длина OTP (6) и параметры TOTP-кода (period 30 с, digits 6, SHA1) остаются константами в коде.** Длину держит аннотация в DTO (гоча №10). TOTP-параметры после того, как первый админ отсканировал QR, менять нельзя: у него сломается вход. Сейчас `30` продублирован в `AdminAuthServiceImpl.java:99` и `:111`, это нужно свести в одну константу. В конфиг уходят только `issuer` и допуск `allowedDiscrepancy`.
8. **Валюту выносим в `bepaid.currency` с валидацией `@Pattern("BYN")`.** Смысл выноса в одном источнике строки, а не в свободе её менять (гоча №11). Свободной настройку сделаем, если когда-нибудь появится мультивалютность, и это будет отдельная миграция.
9. **Тексты уведомлений идут не в `@ConfigurationProperties`, а в `messages.properties` через стандартный Spring `MessageSource`.** Boot автоконфигурирует его сам (`spring.messages.basename=messages`, по умолчанию UTF-8). Это родной механизм Spring для текстов с подстановками (`{0}`), и он готов к локализации. Статично: меняется через рестарт.
10. **CSS-селекторы av.by остаются в коде.** Логика парсера завязана на структуру страницы, а не только на селекторы: `position == "3"` (`AvByParser.java:76`), атрибуты `content`/`title`. Когда av.by меняет вёрстку, обычно правят и код, и `AvByParserTest`. Вынос селекторов создаёт иллюзию, что парсер можно починить без релиза. В конфиг уходят `userAgent`, `timeout` и новый `allowedHosts` (гоча №12).
11. **`BePaidClient`-хардкод чиним в этом плане** (пункт 3.6 чек-листа). `PLAN_REPORT_VIEW.md` осознанно его не трогал.

---

## Инвентаризация

Классы: **С** — статично (env/yml плюс рестарт), **Сек** — секрет (только env, без дефолта в prod), **Д** — динамическое (БД `app_settings`, решение №6), **—** — не выносим (причина в последней колонке).

### Интеграции и URL

| # | Где | Сейчас | Ключ | Тип | Дефолт | Record | Класс |
|---|---|---|---|---|---|---|---|
| 1 | `BePaidClient.java:27` | `"http://localhost:8080/webhooks/bepaid"` | `app.base-url` + путь `/webhooks/bepaid` в коде | `String` | `http://localhost:8080` | `AppProperties` | С (путь — наш же `@PostMapping`, константа) |
| 2 | `BePaidClient.java:28-31` | success/decline/fail/cancel на `localhost:8080/purchase/...` | `app.frontend-url` + пути в коде | `String` | `${app.base-url}` | `AppProperties` | С (фронт может жить на другом домене, пока совпадает с backend) |
| 3 | `BePaidClient.java:25` | `test = true` | `bepaid.test-mode` (уже есть, **подключить**) | `boolean` | `true`, в prod явно `false` | `BePaidProperties` | С, **баг**, гоча №1 |
| 4 | `BePaidClient.java:34` | `"BYN"` | `bepaid.currency` | `String` | `BYN` | `BePaidProperties` | С, решение №8 |
| 5 | `BePaidConfig.java:14` | `"https://checkout.bepaid.by"` | `bepaid.api-url` | `URI`/`String` | `https://checkout.bepaid.by` | `BePaidProperties` | С (в тестах можно направить на WireMock) |
| 6 | `PurchaseServiceImpl.java:115` | `"https://checkout.bepaid.by/#/" + token` | `bepaid.checkout-page-url` | `String` | `https://checkout.bepaid.by/#/` | `BePaidProperties` | С. *Лучше:* bePaid возвращает `checkout.redirect_url`, достаточно добавить поле в `BePaidCheckoutResponse.Checkout`, и конфиг не нужен |
| 7 | `PurchaseServiceImpl.java:59-60` | `@Value("${bepaid.shop-id}")`, `@Value("${bepaid.secret-key}")` | — | — | — | заменить на `BePaidProperties` | Сек (уже env), гоча №4 |
| 8 | `BePaidClient.java:24`, `:44`, `BePaidConfig.java:18` | `"payment"`, `/ctp/api/checkouts`, `X-API-Version: 2` | — | — | — | — | — контракт API bePaid, смена значит смену кода |
| 9 | `application.yml:51` | `app.base-url` не читается | `app.base-url` | `String` | `http://localhost:8080`, prod `${APP_BASE_URL}` | `AppProperties` | С |

### Коммерция

| # | Где | Сейчас | Ключ | Тип | Дефолт | Record | Класс |
|---|---|---|---|---|---|---|---|
| 10 | `PayoutServiceImpl.java:28` | `grossAmountByn * 80 / 100` | `payout.platform-fee-percent` | `int` (`@Min(0) @Max(100)`) | `20` | `PayoutProperties` | **Д** |
| 11 | `PurchaseServiceImpl.java:264` | `plusDays(30)` у `report_access_tokens` | `purchase.access-token-ttl` | `Duration` | `30d` | `PurchaseProperties` | С |
| 12 | — (нового) | нет возможности остановить продажи | `purchase.enabled` | `boolean` | `true` | `PurchaseProperties` | **Д** (kill-switch на время инцидента с bePaid) |
| 13 | `PurchaseServiceImpl.java:269` | 32 байта токена | — | — | — | — | — это параметр безопасности, а не настройка |
| 14 | `PurchaseServiceImpl.java:95-96` | `"Отчёт: " + make + ...` (описание чекаута) | `purchase.checkout.description` | message | `Отчёт: {0} {1} {2}` | `messages.properties` | С |

### Шедулеры

| # | Где | Сейчас | Ключ | Тип | Дефолт | Record | Класс |
|---|---|---|---|---|---|---|---|
| 15 | `Application.java` | нет `@EnableScheduling` | `app.scheduling.enabled` | `boolean` | `true`, в тестах `false` | `SchedulingProperties` | С |
| 16 | — | зона не задана | `app.scheduling.zone` | `String` (`ZoneId`) | `Europe/Minsk` | `SchedulingProperties` | С, гоча №13 |
| 17 | `BePaidReconcileService.java:32` | `"0 */15 * * * *"` | `app.scheduling.reconcile.cron` | `String` (cron) | `0 */15 * * * *` | `SchedulingProperties` | С |
| 18 | `BePaidReconcileService.java:37` | `minusHours(1)` | `app.scheduling.reconcile.pending-older-than` | `Duration` | `1h` | `SchedulingProperties` | С |
| 19 | `PayoutBatchScheduler.java:26` | `"0 0 0 1 * ?"` | `app.scheduling.payout-batch.cron` | `String` (cron) | `0 0 0 1 * ?` | `SchedulingProperties` | С |
| 20 | `PayoutBatchScheduler.java:29-30` | «прошлый месяц» | — | — | — | — | — следует из cron, это бизнес-логика периода |

### Auth: OTP, JWT, TOTP

| # | Где | Сейчас | Ключ | Тип | Дефолт | Record | Класс |
|---|---|---|---|---|---|---|---|
| 21 | `OtpRateLimiter.java:27` | `MAX_REQUESTS = 3` | `otp.rate-limit.max-requests` | `int` (`@Min(1)`) | `3` | `OtpProperties` | **Д** |
| 22 | `OtpRateLimiter.java:28` | `WINDOW_SECONDS = 3600` | `otp.rate-limit.window` | `Duration` | `1h` | `OtpProperties` | С |
| 23 | `OtpService.java:36` | `OTP_TTL_MINUTES = 5` | `otp.code-ttl` | `Duration` | `5m` | `OtpProperties` | С |
| 24 | `OtpService.java:37` | `MAX_ATTEMPTS = 3` | `otp.max-verify-attempts` | `int` (`@Min(1)`) | `3` | `OtpProperties` | С |
| 25 | `OtpService.java:44`, `VerifyOtpRequest.java:14` | 6 цифр | — | — | — | — | —, решение №7 (одна константа `OTP_LENGTH` в коде) |
| 26 | `SendOtpRequest.java:11` | `^\+375\d{9}$` | — | — | — | — | — рынок Беларуси, аннотация не читает конфиг |
| 27 | `OtpExecutorConfig.java:18-21` | core 3 / max 5 / queue 50 / prefix | `otp.executor.core-pool-size`, `.max-pool-size`, `.queue-capacity` | `int` | `3`/`5`/`50` | `OtpProperties.Executor` | С (prefix потока оставить в коде) |
| 28 | `application.yml:20`, `application-local.yml:8` | JWT-секрет в репозитории | `jwt.secret` | `String` (`@NotBlank @Size(min = 32)`) | prod: `${JWT_SECRET}` без дефолта | `JwtProperties` | **Сек** |
| 29 | `JwtServiceImpl.java:36` | `refreshTokenExpiration = 72` (часы) | `jwt.refresh-token-expiration` (уже есть, **подключить**) | `Duration` + `@DurationUnit(MINUTES)` | `43200` (30 д) | `JwtProperties` | С, **баг**, гоча №2 |
| 30 | `application.yml:21,23` | access / admin access в минутах (int) | те же ключи | `Duration` + `@DurationUnit(MINUTES)` | `15` / `1440` | `JwtProperties` | С |
| 31 | `AdminAuthServiceImpl.java:100` | `setAllowedTimePeriodDiscrepancy(1)` | `admin.totp.allowed-discrepancy` | `int` (`@Min(0) @Max(2)`) | `1` | `AdminTotpProperties` | С |
| 32 | `AdminAuthServiceImpl.java:107` | `issuer("Marketplace Admin")` | `admin.totp.issuer` | `String` | `Marketplace Admin` | `AdminTotpProperties` | С (удобно отличать `... (staging)` в Authenticator) |
| 33 | `AdminAuthServiceImpl.java:99,109-111` | period 30, SHA1, digits 6 | — | — | — | — | —, решение №7 (свести в константы) |
| 34 | `SecurityConfig.java:92` | `new BCryptPasswordEncoder()` (strength 10) | — | — | — | — | — можно сделать `security.bcrypt-strength`, но смена значения не ломает старые хэши и нужна раз в годы |
| 35 | `TelegramInitDataValidator.java:26`, `TelegramAuthFilter.java:20`, `JwtAuthFilter.java:39,41` | `"WebAppData"`, `X-Telegram-Data`, `Bearer` | — | — | — | — | — протокол Telegram / RFC 6750 |

### Медиа и парсер

| # | Где | Сейчас | Ключ | Тип | Дефолт | Record | Класс |
|---|---|---|---|---|---|---|---|
| 36 | `MediaServiceImpl.java:30-34` | `Set.of("image/png","image/jpeg","video/mp4")` | `media.allowed-content-types` | `Set<String>` (`@NotEmpty`) | эти три | `MediaProperties` | С |
| 37 | — (чек-лист 3.4) | лимитов размера нет | `media.max-photo-size`, `media.max-video-size` | `DataSize` | `20MB` / `500MB` | `MediaProperties` | С (закладываем сразу, используем при реализации 3.4) |
| 38 | `MediaServiceImpl.java:112-119` | `reports/%s/sections/%s/%s` | — | — | — | — | — смена раскладки теряет уже загруженные объекты |
| 39 | `application.yml:30` | `region: us-east-1` без env | `s3.region` | `String` | `${S3_REGION:us-east-1}` | `S3Properties` | С |
| 40 | `AvByParser.java:19-20` | Chrome/120 User-Agent | `avby.user-agent` | `String` | тот же | `AvByProperties` | С (UA устаревает, av.by может начать резать) |
| 41 | `AvByParser.java:21` | `TIMEOUT_MS = 10_000` | `avby.timeout` | `Duration` | `10s` | `AvByProperties` | С |
| 42 | — | хосты не проверяются | `avby.allowed-hosts` | `Set<String>` | `av.by, cars.av.by` | `AvByProperties` | С, гоча №12 |
| 43 | `AvByParser.java:23-27,75-77` | CSS-селекторы, `YEAR_PATTERN` | — | — | — | — | —, решение №10 |

### Тексты уведомлений (`messages.properties`, решение №9)

| # | Где | Текст | Ключ |
|---|---|---|---|
| 44 | `PurchaseServiceImpl.java:254` | «ссылку и текст добавим позже» (переписывается в Блоке 12) | `notification.purchase.paid` = `Оплата прошла успешно! Ссылка на отчёт: {0}` |
| 45 | `PayoutBatchScheduler.java:70` | «Поздравляем! Ваш выплата за …» (опечатка «Ваш», месяц выводится `JANUARY`) | `notification.payout.batch-ready` |
| 46 | `InspectorServiceImpl.java:91` | «Ваш аккаунт подборщика подтверждён» | `notification.inspector.verified` |
| 47 | `InspectorServiceImpl.java:106-107` | «…заблокирован: » + reason | `notification.inspector.banned` = `…заблокирован: {0}` |
| 48 | `ModerationServiceImpl.java:79` | «Ваш отчёт одобрен и опубликован» | `notification.report.approved` |
| 49 | `ModerationServiceImpl.java:86` | «Ваш запрос на отчёт был одобрен» | `notification.report-request.fulfilled` |
| 50 | `ModerationServiceImpl.java:102` | «Отчёт требует правок: » + reason | `notification.report.revision` |
| 51 | `ModerationServiceImpl.java:118` | «Ваш отчёт удалён: » + reason | `notification.report.deleted` |

### Мёртвые и лишние ключи

| # | Где | Что делать |
|---|---|---|
| 52 | `application.yml:33-34` `unisender.api-key` | Оставить с комментарием `# Блок 4, UnisenderProperties`. Record заводить вместе с клиентом |
| 53 | `application.yml:42-44` `sentry.*` | Удалить или подключить стартер (чек-лист, раздел 5). Без стартера ключи ничего не делают |
| 54 | `application.yml:39` `bepaid.webhook-secret` | Оставить (TODO RSA `Content-Signature`, `PLAN_BEPAID.md` п. 2), **не** ставить `@NotBlank` |
| 55 | `env.example:5-6` `JWT_PRIVATE_KEY`/`JWT_PUBLIC_KEY`, `:20` `TELEGRAM_BOT_SECRET` | Закомментировать с пометкой «RS256 — будущее» / удалить; добавить недостающие (раздел «Профили») |
| 56 | `build.gradle:126-128,141-143` | Креды БД для Flyway/jOOQ codegen. Это build-time, в рантайм не попадает. По желанию `System.getenv('DB_URL') ?: 'jdbc:...'`, вне скоупа |

---

## Как выглядят record'ы (эскизы, не готовый код)

Общий шаблон, на котором держится всё остальное:

```java
@Validated
@ConfigurationProperties(prefix = "otp")
public record OtpProperties(
        @NotNull Duration codeTtl,
        @Min(1) int maxVerifyAttempts,
        @Valid @NotNull RateLimit rateLimit,      // @Valid обязателен, иначе вложенный record не валидируется
        @Valid @NotNull Executor executor
) {
    public record RateLimit(@Min(1) int maxRequests, @NotNull Duration window) {}
    public record Executor(@Min(1) int corePoolSize, @Min(1) int maxPoolSize, @Min(0) int queueCapacity) {}
}
```

```yaml
otp:
  code-ttl: 5m
  max-verify-attempts: 3
  rate-limit:
    max-requests: 3
    window: 1h
  executor:
    core-pool-size: 3
    max-pool-size: 5
    queue-capacity: 50
```

Использование — обычная инъекция через конструктор вместо `static final`:
```java
.set(OTP_CODES.EXPIRES_AT, OffsetDateTime.now().plus(otpProperties.codeTtl()))
```

Проверки, которые нельзя выразить аннотацией, пишутся в **компактном конструкторе** record'а. Он выполняется при биндинге, значит тоже срабатывает на старте:
```java
public record Executor(...) {
    public Executor {
        if (maxPoolSize < corePoolSize) throw new IllegalArgumentException("max-pool-size < core-pool-size");
    }
}
```

Остальные record'ы собираются по тому же шаблону. Что в них:

- **`AppProperties`** (`app`): `@NotBlank String baseUrl` (как в `PLAN_REPORT_VIEW.md`) и `@NotBlank String frontendUrl`. В компактном конструкторе запретить завершающий `/`, потому что код клеит `baseUrl + "/reports/view"`.
- **`SchedulingProperties`** (`app.scheduling`): `boolean enabled`, `@NotNull ZoneId zone`, вложенные `Reconcile(String cron, Duration pendingOlderThan)` и `PayoutBatch(String cron)`. Cron проверяется в компактном конструкторе через `CronExpression.isValidExpression(cron)` (Spring 5.3+). Префикс `app.scheduling` пересекается с `AppProperties` (`app`). Это допустимо: `AppProperties` просто проигнорирует незнакомый вложенный ключ (`ignoreUnknownFields = true` по умолчанию).
- **`JwtProperties`** (`jwt`) → record `(@NotBlank @Size(min = 32) String secret, @DurationUnit(MINUTES) Duration accessTokenExpiration, ... refreshTokenExpiration, ... adminAccessTokenExpiration)`. Метод `getSecretKey()` превращается в `@Bean SecretKey` в отдельном `config/CryptoConfig`. Это уже советовал `PLAN_8H_PART2.md:452`: ключ не пересоздаётся на каждый вызов. `@Size(min = 32)` проверяет символы, а HS256 требует ≥ 32 **байт**. Для ASCII-секрета это одно и то же. Без этой проверки jjwt бросит `WeakKeyException` только при первом логине.
- **`BePaidProperties`** (`bepaid`): к существующим полям добавить `@NotBlank String apiUrl`, `@NotBlank String checkoutPageUrl`, `@Pattern(regexp = "BYN") String currency`. На `shopId`/`secretKey` добавить `@NotBlank`: локально они есть в `application-local.yml`, в тестах — в `@DynamicPropertySource` у `AbstractIntegrationTest.java:74-75`.
- **`PayoutProperties`** (`payout`): `@Min(0) @Max(100) int platformFeePercent`. Формула: `grossAmountByn * (100 - fee) / 100`. Целочисленное деление округляет вниз, копейка остатка остаётся платформе. Запиши это в комментарии, чтобы через полгода это не выглядело багом. Если понадобится 12,5%, переходи на базисные пункты (`int platformFeeBps`, 2000 = 20%).
- **`PurchaseProperties`** (`purchase`): `@NotNull Duration accessTokenTtl`, `boolean enabled`.
- **`MediaProperties`** (`media`): `@NotEmpty Set<String> allowedContentTypes`, `DataSize maxPhotoSize`, `DataSize maxVideoSize`.
- **`AvByProperties`** (`avby`): `@NotBlank String userAgent`, `@NotNull Duration timeout`, `@NotEmpty Set<String> allowedHosts`. В `parse(url)` сначала `URI.create(url).getHost()` проверить по списку, иначе `AppException(PARSER_ERROR)` или новый `ErrorCode`. Jsoup принимает `int` миллисекунд: `timeout((int) props.timeout().toMillis())`.
- **`AdminTotpProperties`** (`admin.totp`): `@NotBlank String issuer`, `@Min(0) @Max(2) int allowedDiscrepancy`. Сейчас `buildVerifier()` вызывается из инициализатора поля (`AdminAuthServiceImpl.java:32`) **до** конструктора, так что properties туда не дойдут. Переноси создание `codeVerifier` в конструктор.

Тексты уведомлений (решение №9):
```properties
# src/main/resources/messages.properties
notification.report.revision=Отчёт требует правок: {0}
```
```java
String text = messageSource.getMessage("notification.report.revision", new Object[]{reasonText}, Locale.forLanguageTag("ru"));
```
Гоча `MessageFormat`: одиночный апостроф `'` в тексте с `{0}` съедается. Писать `''`, а лучше обходиться без апострофов.

---

## Валидация и fail-fast

- `spring-boot-starter-validation` уже в `build.gradle:55`, поэтому `@Validated` на record'ах работает без новых зависимостей. Ошибка биндинга роняет контекст **при старте** с сообщением вида `Binding to target ... OtpProperties failed: Property: otp.rate-limit.max-requests, Value: "0", Reason: must be greater than or equal to 1`. Именно это и нужно: prod не поднимется с кривым конфигом вместо того, чтобы работать с ним.
- Два разных механизма fail-fast, полезно их различать:
  - `${APP_BASE_URL}` **без** `:` в yml: если env не задан, контекст падает на `Could not resolve placeholder`. Годится для prod-профиля.
  - `${JWT_SECRET:}` (пустой дефолт) плюс `@NotBlank`: падение с понятным текстом валидации. Годится для общего `application.yml`.
- Вложенные record'ы валидируются только с `@Valid` на поле (см. эскиз `OtpProperties`). Это частая ловушка: без `@Valid` `@Min` внутри `RateLimit` молча игнорируется.
- **`spring-boot-configuration-processor`** — одна строка в `build.gradle`:
  ```groovy
  annotationProcessor 'org.springframework.boot:spring-boot-configuration-processor'
  ```
  (`compileOnly extendsFrom annotationProcessor` уже настроен, `build.gradle:29-31`). При компиляции появится `META-INF/spring-configuration-metadata.json`, и IDEA начнёт автодополнять `otp.rate-limit.max-requests` в yml и подсвечивать опечатки в ключах. Если процессор идёт в паре с Lombok, порядок не важен, оба работают на этапе `compileJava`.
- Регистрация — решение №2. Шаг миграции:
  ```java
  @SpringBootApplication
  @EnableAsync
  @ConfigurationPropertiesScan("by.marketplace.config")
  public class Application { ... }
  ```
  После этого `@EnableConfigurationProperties({...})` удаляется целиком.

---

## Шедулеры и `@EnableScheduling` (отдельная гоча)

Сейчас ни один `@Scheduled` не работает (гоча №9). Включаем, но так, чтобы в тестах можно было выключить:

```java
@Configuration
@EnableScheduling
@ConditionalOnProperty(prefix = "app.scheduling", name = "enabled", havingValue = "true", matchIfMissing = true)
public class SchedulingConfig {}
```

Почему отдельный класс, а не аннотация на `Application`:
1. `@ConditionalOnProperty` должен висеть на том же классе, что и `@EnableScheduling`, а условие на main-класс не повесишь.
2. Гоча №7: всё с main-класса попадает в `@WebMvcTest`.

В джобах:
```java
@Scheduled(cron = "${app.scheduling.reconcile.cron}", zone = "${app.scheduling.zone}")
```

Нюансы:
- **Плейсхолдер в `@Scheduled` резолвится один раз при старте.** Смена cron — это всегда рестарт, даже с `@RefreshScope`. Поэтому cron-выражения — **С**, а не **Д**.
- **Когда планировщик выключен, плейсхолдеры в `@Scheduled` не резолвятся вообще**: аннотацию некому обрабатывать. Опечатка в имени ключа тесты не уронит, а prod уронит. Страховка: `SchedulingProperties` биндится **всегда**, независимо от `enabled`, валидирует cron (`CronExpression.isValidExpression`) и требует `@NotBlank`. Ключи в `@Scheduled` и в record'е совпадают, так что если ключа нет в yml, падает record.
- Отключить **один** джоб, не трогая остальные: значение `"-"` (`Scheduled.CRON_DISABLED`). Например, `APP_SCHEDULING_PAYOUTBATCH_CRON=-` на staging. `CronExpression.isValidExpression("-")` вернёт `false`, это исключение нужно учесть в компактном конструкторе.
- Порог «старше часа» в reconcile: `OffsetDateTime.now().minus(props.reconcile().pendingOlderThan())`.
- Пул планировщика по умолчанию однопоточный. Для двух редких джобов это нормально. Если понадобится больше, есть стандартное `spring.task.scheduling.pool.size`, свой record не нужен. `spring.task.execution.*` к кастомному `otpTaskExecutor` **не** применяется: он создан вручную, поэтому для него нужен `otp.executor.*`.
- Несколько инстансов — ShedLock (чек-лист 3.8), вне скоупа.

В тестах:
```java
@TestPropertySource(properties = {
        "telegram.bot-token=test-token",
        "jwt.secret=test-secret-key-must-be-at-least-32-bytes-long!!",
        "app.scheduling.enabled=false"
})
public abstract class AbstractIntegrationTest { ... }
```
Бины `BePaidReconcileService`/`PayoutBatchScheduler` остаются в контексте, выключаются только триггеры. `ReconcileFlowTest`/`PayoutBatch*FlowTest` продолжают вызывать `reconcile()`/`createMonthlyBatches()` напрямую, ничего не меняется.

---

## Динамические настройки: варианты и рекомендация

Кандидаты, которые имеет смысл менять без релиза и без рестарта: **комиссия** (#10), **kill-switch продаж** (#12), **лимит OTP** (#21, например во время атаки на SMS-бюджет). Тексты сюда не включаем: для MVP хватает рестарта.

| Вариант | Как | Плюсы | Минусы для нашего проекта |
|---|---|---|---|
| **A. Просто рестарт** | env → redeploy | ноль кода | комиссия и kill-switch требуют деплоя; в инцидент это минуты простоя и руки DevOps |
| **B. `@RefreshScope` + actuator `/actuator/refresh`** (+ Spring Cloud Config) | `spring-cloud-starter` + `spring-boot-starter-actuator` + BOM 2025.0.x под Boot 3.5; `POST /actuator/refresh` перечитывает `Environment` | стандарт Spring Cloud | (1) env-переменные живого процесса не меняются, нужен внешний источник: Config Server с git или `spring.config.import=file:`; (2) **records `final`**, CGLIB-прокси `@RefreshScope` для них не строится, а `ConfigurationPropertiesRebinder` не умеет пересоздавать constructor-bound бины. Пришлось бы вернуться к мутабельным классам с сеттерами; (3) cron не обновится всё равно; (4) несколько инстансов требуют Spring Cloud Bus; (5) actuator-эндпоинт надо закрывать security. Слишком тяжело ради трёх чисел |
| **C. Таблица `app_settings` в БД + кеш + админский эндпоинт** | миграция, сервис, `/admin/settings` | меняется из админки, аудит «кто и когда», работает на N инстансах без Bus | ~150 строк кода; значения строковые, нужна типизация и валидация на записи |

**Рекомендация для MVP: C, только для трёх ключей. Всё остальное — A.** Обоснование:
- Админка у проекта уже есть (`/admin/**` под `hasRole("ADMIN")`, `SecurityConfig.java:53`). Эндпоинт настроек ложится туда без новой инфраструктуры.
- Смена комиссии — бизнес-решение, которое принимает админ, а не DevOps. Смена должна оставлять след (`updated_by`).
- БД уже есть, jOOQ уже есть. Spring Cloud — новая большая зависимость ради трёх чисел.

Дизайн C (эскиз):

1. **Миграция** (следующий свободный `V0xx`; в чек-листе `V010` уже зарезервирован под UNIQUE отчётов, сверяйся):
   ```sql
   CREATE TABLE app_settings (
       key        TEXT PRIMARY KEY,
       value      TEXT NOT NULL,
       updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
       updated_by UUID REFERENCES admins(id)
   );
   ```
   **Строк не сидируем.** Таблица хранит только **переопределения**: нет строки — действует yml-дефолт из `PayoutProperties`/`OtpProperties`/`PurchaseProperties`. Удаление строки (`DELETE /admin/settings/{key}`) означает «вернуть дефолт».
2. **Белый список ключей** — enum с типом и границами. Произвольные ключи в таблицу не пишутся:
   ```java
   public enum SettingKey {
       PLATFORM_FEE_PERCENT("payout.platform-fee-percent"),
       PURCHASES_ENABLED("purchase.enabled"),
       OTP_MAX_REQUESTS("otp.rate-limit.max-requests");
       // + метод validate(String raw), который парсит и проверяет диапазон
   }
   ```
3. **Интерфейс, от которого зависят сервисы**. Потребители не знают, откуда значение:
   ```java
   public interface BusinessSettings {
       int platformFeePercent();
       boolean purchasesEnabled();
       int otpMaxRequests();
   }
   ```
   На этапе статического выноса (шаг 5 порядка) реализация читает только properties. На этапе C появляется реализация «БД поверх properties», и `PayoutServiceImpl`/`OtpRateLimiter`/`PurchaseServiceImpl` не меняются.
4. **Кеш — ленивый TTL, а не `@Scheduled`-перезагрузка.** Ловушка: если перечитывать таблицу по расписанию, то в тестах (`app.scheduling.enabled=false`) кеш никогда не загрузится. Вместо этого `volatile Map<String,String>` и `volatile Instant loadedAt`: при чтении, если `loadedAt + ttl < now`, перечитать. TTL задаётся ключом `app.settings.cache-ttl: 30s` (статичный). На `PUT` из админки после записи в БД кеш сбрасывается сразу. Другие инстансы увидят изменение максимум через TTL, для комиссии и лимитов этого достаточно.
5. **Эндпоинты** (`admin/controller/SettingsController`): `GET /admin/settings` — эффективные значения с `source: db|default`; `PUT /admin/settings/{key}` `{ "value": "15" }` — валидация через `SettingKey.validate`, иначе 400; `DELETE /admin/settings/{key}`.
6. **Семантика комиссии.** Комиссия читается в момент `applySuccessfulPayment` → `createPayout`, то есть **в момент оплаты, а не инициации**. Сумма выплаты фиксируется в `inspector_payouts.amount_byn`, поэтому последующая смена комиссии на прошлые начисления не влияет. По желанию добавь колонку `inspector_payouts.platform_fee_percent` для аудита «по какой ставке посчитано».
7. **Kill-switch.** В начале `initiatePurchase`: `if (!settings.purchasesEnabled()) throw new AppException(ErrorCode.PURCHASES_DISABLED)` (новый код, 503). Вебхуки и reconcile **не** выключаются: уже начатые оплаты должны доехать.

---

## Профили и env

**`application.yml` — общие дефолты (все значения из таблицы инвентаризации) и секреты как `${ENV:}`.** Фрагмент:
```yaml
jwt:
  secret: ${JWT_SECRET:}
  access-token-expiration: 15        # минуты (@DurationUnit)
  refresh-token-expiration: 43200    # 30 дней
  admin-access-token-expiration: 1440
app:
  base-url: ${APP_BASE_URL:http://localhost:8080}
  frontend-url: ${app.base-url}
  scheduling:
    enabled: true
    zone: Europe/Minsk
    reconcile:
      cron: "0 */15 * * * *"
      pending-older-than: 1h
    payout-batch:
      cron: "0 0 0 1 * ?"
payout:
  platform-fee-percent: 20
```

**Relaxed binding.** Для несекретных ключей `${ENV:default}` в yml **не нужен**: Spring сам сопоставляет env-переменную с ключом. Правило: точки превращаются в `_`, **дефисы удаляются**, всё в верхнем регистре. `otp.rate-limit.max-requests` ← `OTP_RATELIMIT_MAXREQUESTS=5`, `app.scheduling.enabled` ← `APP_SCHEDULING_ENABLED=false`. Явный `${...}` оставляем только там, где имя env «человеческое» и уже задокументировано (`DB_URL`, `S3_ENDPOINT`, `JWT_SECRET`).

**`application-local.yml` — только отличия от общего.** Сейчас файл дублирует блоки `jwt`/`s3`/`bepaid` целиком. Оставить dev-секреты (`jwt.secret`, `telegram.bot-token`, `bepaid.*: test`), MinIO-эндпоинт, `logging.level`. Дополнительно можно `app.scheduling.enabled: false`, чтобы reconcile не ходил в bePaid с фейковыми ключами каждые 15 минут.

**`application-prod.yml` — новый:**
```yaml
app:
  base-url: ${APP_BASE_URL}          # без дефолта → не стартуем без env
bepaid:
  test-mode: ${BEPAID_TEST_MODE}     # явно, без дефолта: деньги
logging:
  level:
    by.marketplace: INFO
```
Секреты (`JWT_SECRET`, `BEPAID_*`, `S3_*`, `TELEGRAM_BOT_TOKEN`) уже закрыты `@NotBlank`, дублировать их в prod-файле не нужно.

**Тесты:**
- `src/test/resources/application-test.yml` (профиль `test`, `@WebMvcTest`): добавить `jwt.secret` и значения для каждого нового обязательного секрета, если properties остаются на main-классе (решение №2).
- `AbstractIntegrationTest`: `@TestPropertySource` из раздела «Шедулеры».
- **Никогда не создавай `src/test/resources/application.yml`.** Он перекроет основной `application.yml` целиком (одно имя на classpath, тестовые ресурсы идут первыми), и все дефолты пропадут.

**`env.example` — привести к коду:**
```dotenv
SPRING_PROFILES_ACTIVE=local
APP_BASE_URL=http://localhost:8080
JWT_SECRET=                      # >= 32 символов, HS256
# JWT_PRIVATE_KEY= / JWT_PUBLIC_KEY=   — под будущий RS256, сейчас не используются
S3_REGION=us-east-1
BEPAID_TEST_MODE=true            # в prod: false
# TELEGRAM_BOT_SECRET — не используется, удалить
```

---

## Как тестировать

1. **Валидация record'ов — `ApplicationContextRunner`, без Spring Boot-контекста и без Docker.** Быстро, работает в песочнице:
   ```java
   private final ApplicationContextRunner runner = new ApplicationContextRunner()
           .withUserConfiguration(Cfg.class);

   @EnableConfigurationProperties(OtpProperties.class)
   static class Cfg {}

   @Test
   void zeroMaxRequests_failsOnStartup() {
       runner.withPropertyValues("otp.code-ttl=5m", "otp.max-verify-attempts=3",
                                 "otp.rate-limit.max-requests=0", "otp.rate-limit.window=1h", ...)
             .run(ctx -> assertThat(ctx).hasFailed());
   }
   ```
   Проверять `hasFailed()` и, при желании, `getStartupFailure()` с `BindValidationException` в корне. Так же проверяются некорректный cron, `baseUrl` с `/` на конце и `maxPoolSize < corePoolSize`.
2. **Дефолты из `application.yml` равны прежнему хардкоду** — регрессия «вынос не поменял поведение»:
   ```java
   new ApplicationContextRunner()
           .withInitializer(new ConfigDataApplicationContextInitializer())   // грузит application.yml
           .withUserConfiguration(Cfg.class)
           .run(ctx -> assertThat(ctx.getBean(PayoutProperties.class).platformFeePercent()).isEqualTo(20));
   ```
3. **Выключение планировщика:**
   ```java
   runner.withUserConfiguration(SchedulingConfig.class)
         .withPropertyValues("app.scheduling.enabled=false")
         .run(ctx -> assertThat(ctx).doesNotHaveBean(ScheduledAnnotationBeanPostProcessor.class));
   ```
   И парный тест с `true` → `hasSingleBean(...)`.
4. **Логика с параметром — unit-тестом, а не новым `@SpringBootTest`.** Каждый уникальный набор `@TestPropertySource` создаёт **новый** Spring-контекст (кеш контекстов различает их), а это лишние секунды на старт. Комиссию 10% проверяй так: `new PayoutServiceImpl(dsl, new PayoutProperties(10))` или через `BusinessSettings`-заглушку. На этапе C можно просто вставить строку в `app_settings` в интеграционном тесте, и контекст не пересоздаётся.
5. **Существующие тесты, которые правятся:** `JwtServiceTest` (конструктор record'а вместо сеттеров, гоча №8); `OtpRateLimitTest` — заменить литерал `3` на `otpProperties.rateLimit().maxRequests()`, чтобы тест не ломался от смены дефолта; новый тест на refresh TTL в 30 дней (гоча №2); тест на `BePaidClient`, что `test` в запросе берётся из `bepaid.test-mode` (гоча №1): `@MockitoBean` не подойдёт, нужен `MockRestServiceServer` или unit-тест с захватом тела.
6. **Эндпоинт настроек (этап C)** — интеграционный `SettingsFlowTest extends AbstractIntegrationTest`: `PUT` комиссии 10 → оплата через вебхук → `inspector_payouts.amount_byn == 90000`; `PUT` с `150` → 400; `DELETE` → снова 80000; `purchase.enabled=false` → `POST /purchases` → 503.

---

## Порядок реализации (каждый шаг компилируется)

1. **Инфраструктура.** `spring-boot-configuration-processor` в `build.gradle`; `@ConfigurationPropertiesScan` вместо `@EnableConfigurationProperties` (решение №2). `./gradlew compileJava` — поведение не меняется.
2. **`AppProperties`** — если Блок 12 ещё не сделал, то `baseUrl` по `PLAN_REPORT_VIEW.md`, затем расширение `frontendUrl` и `@Validated`. `BePaidClient` получает `AppProperties` + `BePaidProperties`: URL-ы (#1-2), **`testMode` (#3)**, `currency` (#4). `BePaidConfig` → `apiUrl` (#5). `PurchaseServiceImpl`: `@Value` → `BePaidProperties` (#7), `checkoutPageUrl` или `redirect_url` (#6).
3. **`JwtProperties` → record** + `CryptoConfig` с бином `SecretKey` + `jwt.secret: ${JWT_SECRET:}` + подключить `refreshTokenExpiration` (#29). В том же шаге: `JwtServiceTest`, `jwt.secret` в `AbstractIntegrationTest` и `application-test.yml`, `application-local.yml`.
4. **Шедулеры.** `SchedulingProperties` + `SchedulingConfig` (`@EnableScheduling` + `@ConditionalOnProperty`) + плейсхолдеры и `zone` в обоих `@Scheduled` + `app.scheduling.enabled=false` в `AbstractIntegrationTest`. Включение и выключение — **один** шаг (гоча №9).
5. **`OtpProperties`** (#21-24, #27) → `OtpService`, `OtpRateLimiter`, `OtpExecutorConfig`. Константа `OTP_LENGTH` в коде (#25). Поправить `OtpRateLimitTest`.
6. **`PayoutProperties` + `PurchaseProperties`** (#10-12). Сразу через интерфейс `BusinessSettings` с properties-реализацией, чтобы этап C не трогал потребителей.
7. **`MediaProperties`, `AvByProperties`** (#36-37, #40-42) + проверка хоста в `AvByParser` (гоча №12) + тест на запрещённый хост в `AvByParserTest`.
8. **`AdminTotpProperties`** (#31-33): создание `codeVerifier` перенести в конструктор, `30`/`6` — в константы.
9. **`messages.properties`** (#44-51, #14) + `MessageSource` в 4 сервиса. Попутно исправить «Ваш выплата» и формат месяца.
10. **Профили и env**: `application-prod.yml`, почистить `application-local.yml`, `env.example`, мёртвые ключи (#52-55).
11. **Тесты на properties** (`ApplicationContextRunner`, раздел «Как тестировать», пункты 1-3). Их можно писать и параллельно с шагами 2-8, по одному на record.
12. **(Опционально, после MVP) Этап C:** миграция `app_settings` → `SettingKey` → реализация `BusinessSettings` «БД поверх properties» с ленивым TTL-кешем → `SettingsController` → `ErrorCode.PURCHASES_DISABLED` → `SettingsFlowTest`.

После каждого шага запускай `./gradlew compileJava compileTestJava`. `./gradlew test` запускай вне sandbox-сессии: Testcontainers там недоступны. Тесты из пунктов 1-3 раздела «Как тестировать» Docker не требуют и пройдут где угодно.
