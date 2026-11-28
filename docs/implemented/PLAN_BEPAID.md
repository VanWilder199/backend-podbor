# Block 9 — платежи bePaid

## Контекст

Блок 7 (отчёты) и Блок 8 (модерация, `PLAN_MODERATION.md`) уже реализованы: отчёт может дойти до `status='published'` (`ReportStatus.PUBLISHED`), у него есть `reports.price_byn` (`BIGINT`, копейки — так уже используется в `ModerationFlowTest`, например `150000L`). Но купить его до сих пор нечем — `purchase/`-пакета нет вообще, таблиц `purchases`/`report_access_tokens`/`idempotency_keys`/`inspector_payouts` нет в накатанных миграциях (`V001`–`V008`).

Из `IMPLEMENTATION_PLAN.md` (Блок 9): `IdempotencyService`, `PurchaseService` (`initiatePurchase`/`handleWebhook`/`createAccessToken`), `PayoutService` (`createPayout`/`markAsPaid`), `BePaidWebhookController`, `BePaidReconcileService`, `PurchaseController`. В `application.yml` уже есть заготовка:
```yaml
bepaid:
  shop-id: ${BEPAID_SHOP_ID:}
  secret-key: ${BEPAID_SECRET_KEY:}
  webhook-secret: ${BEPAID_WEBHOOK_SECRET:}
```
(вписана заранее, ещё на Блоке 0, вместе с `s3`/`unisender`/`telegram` — но `BePaidProperties`-класса под неё пока нет, ни один ключ нигде не читается.)

**Не входит в этот блок** (следующие блоки по графу зависимостей `IMPLEMENTATION_PLAN.md`):
- Блок 11 — `PayoutController` (`GET /admin/payouts`, `POST /admin/payouts/{id}/pay`, где `{id}` — теперь `payout_batches.id`, см. решение №8a) и верификация/бан подборщиков. `PayoutService.markAsPaid(...)` в этом блоке появляется как метод сервиса (так зафиксировано в `IMPLEMENTATION_PLAN.md`), но HTTP-эндпоинт для админа — нет, это Блок 11.
- Блок 12 — `GET /reports/view?token=...` (просмотр отчёта покупателем по токену) и presigned GET URL для медиа. В этом блоке токен только **создаётся и сохраняется** (`report_access_tokens`), потребитель эндпоинта появится позже.
- Реальная выдача денег подборщику (банковский перевод/ERIP) — вне рамок приложения вообще, ни в одном блоке `IMPLEMENTATION_PLAN.md`. `inspector_payouts` — это бухгалтерская запись "сколько должны и выплачено ли", саму выплату администратор делает вручную вне системы, `markAsPaid` только помечает факт.

## Важное открытие — реальный bePaid устроен не так, как описано в `IMPLEMENTATION_PLAN.md`

`IMPLEMENTATION_PLAN.md` (раздел "Нетривиальные моменты") утверждает: *"bePaid валюта — код `BYR` (не BYN) в API"* и *"HMAC-SHA256 верификация подписи"* для вебхука. Проверено по официальной документации bePaid (`docs.bepaid.by`) — оба утверждения не подтвердились:

1. **Валюта — `BYN`, не `BYR`.** `BYR` — старый белорусский рубль, из обращения выведен деноминацией 2016 года. Текущий работающий bePaid принимает ISO-код `BYN`. Это просто устаревшее/ошибочное допущение в исходном плане, no источник для `BYR` не подтверждён — используем `BYN` без вопросов.
2. **Вебхук аутентифицируется не HMAC-подписью на секрете, а HTTP Basic Auth тем же `shop_id`/`secret_key`, что и исходящие запросы.** Дополнительно bePaid подписывает тело RSA-подписью в заголовке `Content-Signature`, но проверка требует RSA **публичного ключа bePaid**, который выдаётся отдельно через личный кабинет — в конфиге его нет (`bepaid.webhook-secret` — не про это). Реализовывать RSA-проверку без ключа нельзя, и её нет смысла подделывать: fallback на "просто HTTP Basic с уже известными `shop_id`/`secret_key`" — это ровно то, что описывает документация как минимально необходимый уровень аутентификации запроса. `bepaid.webhook-secret` в этом блоке остаётся **неиспользуемым** полем — TODO на будущее, когда/если будет подключаться реальный RSA `Content-Signature`.

Источники: [Webhook notifications](https://docs.bepaid.by/en/using_api/webhooks/), [Получение токена платежа](https://docs.bepaid.by/ru/integration/widget/payment_token/), [Get a transaction status by the payment token](https://docs.bepaid.by/en/integration/widget/query/).

Реальная форма API (Checkout API), на которую опирается весь этот план:
- `POST https://checkout.bepaid.by/ctp/api/checkouts` — создание платежа. Авторизация: HTTP Basic (`shop_id`:`secret_key`), заголовки `Content-Type: application/json`, `Accept: application/json`, `X-API-Version: 2`. Тело — вложенный `checkout.{transaction_type, test, settings.{notification_url, success_url, decline_url, fail_url, cancel_url}, order.{amount, currency, description, tracking_id}}`. Ответ — `checkout.token`; redirect-страница для покупателя — `https://checkout.bepaid.by/#/{token}`.
- `GET https://checkout.bepaid.by/ctp/api/checkouts/{token}` — статус платежа по токену (для reconcile). Ответ — `checkout.gateway_response.payment.{uid, status, amount, currency}`.
- Вебхук на `notification_url` — POST с телом `{"transaction": {"uid", "status" ("successful"/"failed"/"expired"/...), "amount", "currency", "tracking_id", "message"}}`.
- `amount` — целое число в минимальных единицах валюты (копейках) — совпадает с уже принятой в схеме единицей `reports.price_byn`, ничего пересчитывать не нужно.
- `tracking_id` — наш собственный идентификатор заказа, который bePaid возвращает как есть в вебхуке и в статусе. Кладём туда `purchases.id` (UUID-строку) — так вебхук/reconcile находят нашу запись без доп. поиска.

---

## Зафиксированные решения

1. **Новый пакет `purchase/`, не `car/`.** Покупки/платежи — отдельный bounded context от контента отчёта (`car/`) и модерации (`admin/`); по аналогии с тем, как модерация не легла в `car/`, а завела свой пакет (`PLAN_MODERATION.md`, решение №1). Структура внутри — `purchase/service`, `purchase/service/impl`, `purchase/dto`, `purchase/controller` (`PurchaseController`, `BePaidWebhookController`), плюс отдельный подпакет `purchase/bepaid/` — см. решение №2.
2. **`purchase/bepaid/` — отдельный подпакет только для интеграции с внешним API**, по аналогии с тем, что `AvByParser` в Блоке 5 инкапсулирует всё общение с av.by (CSS-селекторы, HTTP-ошибки) в одном классе, не размазывая по `CarService`. Здесь интеграция сложнее (создание платежа + опрос статуса + разбор вебхука, три разных wire-DTO), поэтому не один класс, а подпакет: `BePaidClient` (обёртка над `RestClient`), `BePaidCheckoutRequest`/`BePaidCheckoutResponse`/`BePaidCheckoutStatusResponse`/`BePaidWebhookPayload` — DTO, повторяющие вложенную форму реального bePaid JSON (см. выше), не наши доменные модели. `purchase/dto/` остаётся для доменных DTO (`PurchaseDto`, `InitiatePurchaseResponse`), которые видит наш собственный API — коллизий имён/смешения двух разных "форм данных" в одном пакете не будет.
3. **`IdempotencyService` — в `shared/`, не в `purchase/`.** Как и `GlobalExceptionHandler`/`AppException`, это сквозная инфраструктура, а не бизнес-логика платежей — потенциально пригодится любому будущему вебхуку (не только bePaid), поэтому не привязываем к пакету платежей.
4. **`IdempotencyService` — простой `boolean claim(String key)`, а не generic `processIdempotent(key, payload, handler)` из `IMPLEMENTATION_PLAN.md`.** В кодовой базе нет ни одного generic-обёрточного метода такого рода (`ModerationServiceImpl`/`ReportServiceImpl` — везде явный императивный код с guard-методами, бросающими исключение или возвращающими найденную запись). `claim(key)` — `INSERT INTO idempotency_keys(idempotency_key) VALUES(?) ON CONFLICT DO NOTHING RETURNING id`, `true` если вставилось (первый раз), `false` если конфликт (уже обработан). Вызывающий код (`PurchaseServiceImpl.handleWebhook`) сам решает, что делать при `false` (просто `return`) — граница транзакции видна в месте вызова, а не спрятана внутри generic-хелпера.
5. **Схема `purchases` — партиционная уникальность через частичный `UNIQUE INDEX`, тот же приём, что `refresh_tokens_hash_idx` (`V002`).** `UNIQUE(report_id, buyer_id) WHERE status IN ('pending', 'paid')` — так дубль-покупка блокируется, только пока покупка активна; отменённая/просроченная (`failed`) не мешает купить снова (иначе один неудавшийся платёж навсегда бы блокировал покупателя — тот самый риск, из-за которого в `IMPLEMENTATION_PLAN.md` вообще появился `BePaidReconcileService`).
6. **`purchases.bepaid_checkout_token` — колонка, которой не было в `IMPLEMENTATION_PLAN.md`, но без неё `BePaidReconcileService` физически невозможен.** План предполагал "GET к bePaid API по каждому `purchase_id`" — но реальный статус-эндпоинт (`GET /ctp/api/checkouts/{token}`) принимает только токен чекаута, не наш внутренний ID. Токен приходит в ответе на создание платежа и должен быть сохранён сразу же, иначе reconcile нечем будет опрашивать.
7. **Создание платежа — не одна транзакция.** `INSERT INTO purchases(status='pending', ...)` коммитится отдельно от вызова `bePaidClient.createCheckout(...)` (блокирующий HTTP-запрос наружу), после чего отдельным `UPDATE` дописывается `bepaid_checkout_token`. Держать открытую БД-транзакцию/соединение на всё время внешнего HTTP-запроса — плохая практика (долгая блокировка пула соединений на время сетевого раунд-трипа к чужому серверу). Если `createCheckout` упал (таймаут, 5xx от bePaid) — `purchases.status` переводится в `'failed'` отдельным вызовом, наружу летит `AppException(BEPAID_REQUEST_FAILED)`; партиционный индекс из решения №5 гарантирует, что покупатель сможет попробовать снова.
8. **`inspector_payouts.amount_byn` — то, что подборщик реально получает (80% от `purchases.amount_byn`), не размер комиссии.** `IMPLEMENTATION_PLAN.md`: `fee = gross * 20%`. Храним итоговую сумму выплаты, а не комиссию отдельно — для MVP этого достаточно (комиссия всегда легко пересчитывается как `gross - amount_byn`, отдельная колонка под неё была бы информацией, которую никто в этом блоке не читает).
8a. **Пересмотрено: выплата — не по каждой покупке, а раз в месяц одним переводом на подборщика.** Причина пересмотра: платить по каждой продаже отдельно — накладно и сложно администрировать вручную (сама выплата и так делается вручную вне системы, см. пункт 3 в начале документа — по одной на каждую продажу это станет десятками ручных переводов в месяц на активного подборщика). `inspector_payouts` перестаёт быть "платёжной" сущностью со своим `status`/`paid_at` — это только **начисление** (accrual): факт и сумма того, что причитается подборщику за конкретную покупку, без состояния "к оплате"/"оплачено". Платёжная сущность — новая таблица `payout_batches` (см. схему ниже): одна строка = один перевод одному подборщику за один календарный месяц, агрегирующий N начислений. `PayoutService.createPayout(...)` теперь только пишет строку начисления и не шлёт уведомление — уведомлять "у вас выплата" преждевременно, самой выплаты ещё нет, она появится только вместе с батчем. Агрегация — новый scheduled-компонент `PayoutBatchScheduler` (см. ниже), по аналогии с `BePaidReconcileService`: не метод `PayoutService`, а отдельный `@Component` с `@Scheduled` — тот же принцип разделения "сервис = операции по требованию" / "scheduler = периодическая фоновая работа", что уже применён к сверке платежей.
9. **`PayoutService.markAsPaid(payoutBatchId, adminId)` теперь работает с `payout_batches`, не с `inspector_payouts` (пересмотрено вместе с пунктом 8a).** Реализуется как метод сервиса (по `IMPLEMENTATION_PLAN.md`), но без контроллера. HTTP-эндпоинт `POST /admin/payouts/{id}/pay` — Блок 11, там `{id}` будет означать `payout_batches.id`. `UPDATE payout_batches SET status='paid', paid_at=now() WHERE id=? AND status='pending'`, 0 обновлённых строк → новый `ErrorCode.PAYOUT_NOT_FOUND` (батч уже оплачен или не существует — переиспользовать `PURCHASE_NOT_FOUND` для другой сущности больше не к месту, раз появилась отдельная таблица). `adminId` по-прежнему нигде не логируется (в отличие от `moderation_log` у Блока 8) — для payout-аудита отдельного лога в этом блоке не заводим, это не входит в `IMPLEMENTATION_PLAN.md` для Блока 9; если понадобится — добавляется вместе с Блоком 11 контроллером.
10. **Вебхук — публичный маршрут через существующий `defaultChain`, не новый security-chain.** Один `.requestMatchers("/webhooks/**").permitAll()` в уже существующем `SecurityConfig.defaultChain` (Блок 1) — по тому же принципу, что там уже стоит `.requestMatchers("/admin/auth/**").permitAll()` в `adminChain` (Блок 2). Отдельный `@Order`-чейн ради одного паблик-маршрута — не нужен: `JwtAuthFilter` на отсутствии `Authorization: Bearer` просто не устанавливает `SecurityContext` и пропускает запрос дальше (см. `JwtAuthFilter.java:41-44`), а Basic-заголовок бePaid до Spring Security вообще не долетает как аутентификация — его читает и проверяет сам `BePaidWebhookController` вручную (решение №11).
11. **Проверка Basic Auth на вебхуке — вручную в контроллере, не через Spring Security `httpBasic()`.** Тот же паттерн, что уже применён к Telegram (`TelegramAuthFilter`/`TelegramInitDataValidator` — ручной разбор заголовка + `MessageDigest.isEqual` для сравнения без тайминг-атак, `TelegramInitDataValidator.java:65`), а не встроенный механизм фреймворка: маршрут должен остаться "публичным" с точки зрения Spring Security (bePaid не проходит наш логин/пароль пользователя), а проверяем мы свой собственный секрет в теле бизнес-логики.
12. **`app.base-url` — новый конфиг-ключ, которого не было ни в одном из блоков 0–8.** Нужен, чтобы собрать `notification_url` (куда bePaid шлёт вебхук) и `success_url`/`decline_url`/`fail_url`/`cancel_url` (куда bePaid редиректит браузер покупателя после оплаты). Фронтенда в этом репозитории нет вообще ни для одной страницы — так что `success/decline/fail/cancel` пока указывают на несуществующие пути (`/purchases/success` и т.д.), это нормально для чисто бэкендового MVP: значение имеет только `notification_url`, оно реально дергается сервером bePaid, а редиректы увидит только сам покупатель в браузере (TODO: заменить на реальный фронтенд, когда/если он появится — не блокирует этот блок).
13. **`ReportStatus.PUBLISHED.getCode()` для проверки покупаемости — переиспользуем enum из Блока 8** (`car/enums/ReportStatus.java`), тот же, что уже применяет `ModerationServiceImpl`. `ReportServiceImpl` пока сам ещё не мигрировал на enum (там остались сырые строки `"draft"`/`"pending_review"`) — в рамках этого блока это не трогаем, это отдельный маленький рефакторинг не по теме платежей.
14. **`NotificationSender` без новых методов.** Существующий `notify(Channel, String, String)` (добавлен в Блоке 8) полностью подходит для "оплата прошла" / "отчёт куплен, начислена выплата" — обычные текстовые сообщения, как и в модерации. Уведомление о неуспешном платеже (`failed`/`expired`) покупателю — сознательно не добавляем в этот блок: `IMPLEMENTATION_PLAN.md` про это не говорит, а покупатель и так увидит неуспех сразу в браузере на `fail_url`/`decline_url` (YAGNI, тот же принцип, что в `PLAN_AVBY_PARSER.md`, решение №4).

---

## Схема — `V009__create_commerce_tables.sql`

```sql
CREATE TABLE purchases (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    report_id UUID NOT NULL REFERENCES reports(id),
    buyer_id UUID NOT NULL REFERENCES users(id),
    amount_byn BIGINT NOT NULL,
    status TEXT NOT NULL DEFAULT 'pending',
    bepaid_checkout_token TEXT,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    paid_at TIMESTAMPTZ
);

CREATE UNIQUE INDEX purchases_report_buyer_active_idx
    ON purchases (report_id, buyer_id)
    WHERE status IN ('pending', 'paid');

CREATE TABLE idempotency_keys (
    id BIGSERIAL PRIMARY KEY,
    idempotency_key TEXT NOT NULL UNIQUE,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE report_access_tokens (
    id BIGSERIAL PRIMARY KEY,
    purchase_id UUID NOT NULL REFERENCES purchases(id),
    token_hash TEXT NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL,
    revoked_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE UNIQUE INDEX report_access_tokens_hash_idx
    ON report_access_tokens (token_hash)
    WHERE revoked_at IS NULL;

CREATE TABLE payout_batches (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    inspector_id UUID NOT NULL REFERENCES inspectors(id),
    period_start DATE NOT NULL,
    period_end DATE NOT NULL,
    amount_byn BIGINT NOT NULL,
    status TEXT NOT NULL DEFAULT 'pending',
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    paid_at TIMESTAMPTZ
);

CREATE TABLE inspector_payouts (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    purchase_id UUID NOT NULL REFERENCES purchases(id),
    inspector_id UUID NOT NULL REFERENCES inspectors(id),
    amount_byn BIGINT NOT NULL,
    payout_batch_id UUID REFERENCES payout_batches(id),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
```
`report_access_tokens_hash_idx` — тот же приём частичного уникального индекса, что `refresh_tokens_hash_idx` (`V002`): хэш должен быть уникален только пока токен не отозван.

`inspector_payouts` (решение №8a) — только начисление: без `status`/`paid_at`, платёжное состояние целиком живёт в `payout_batches`. `payout_batch_id` — `NULL`, пока начисление не попало ни в один батч; заполняется `PayoutBatchScheduler`-ом при ежемесячной агрегации и после этого уже не меняется (батч закрыт по составу, меняется только его собственный `status`).

**Проверка:** `./gradlew flywayMigrate generateJooq` → появляются `Purchases`/`PurchasesRecord`, `IdempotencyKeys`, `ReportAccessTokens`, `PayoutBatches`, `InspectorPayouts`.

---

## Новые `ErrorCode`

| Код | HTTP | Когда |
|---|---|---|
| `REPORT_NOT_PUBLISHED` | 409 | `initiatePurchase` вызван на отчёте не в статусе `published` |
| `PURCHASE_ALREADY_EXISTS` | 409 | у покупателя уже есть `pending`/`paid` покупка этого отчёта |
| `PURCHASE_NOT_FOUND` | 404 | (используется внутри reconcile при работе с несуществующим `purchase_id`) |
| `PAYOUT_NOT_FOUND` | 404 | `markAsPaid` вызван на несуществующем/уже оплаченном `payout_batches.id` (решение №8a) |
| `INVALID_WEBHOOK_SIGNATURE` | 401 | Basic Auth заголовок вебхука не совпал с `shop_id`/`secret_key` |
| `BEPAID_REQUEST_FAILED` | 502 | исходящий запрос к bePaid (создание чекаута или reconcile-опрос) упал по таймауту/5xx |

---

## Конфиг

### `config/BePaidProperties.java`
```java
@ConfigurationProperties(prefix = "bepaid")
public record BePaidProperties(
        String shopId,
        String secretKey,
        String webhookSecret,       // не используется в этом блоке — см. "Важное открытие", пункт 2
        @DefaultValue("true") boolean testMode
) {}
```
`application.yml` — добавить одну строку в существующий блок `bepaid:`:
```yaml
bepaid:
  shop-id: ${BEPAID_SHOP_ID:}
  secret-key: ${BEPAID_SECRET_KEY:}
  webhook-secret: ${BEPAID_WEBHOOK_SECRET:}
  test-mode: ${BEPAID_TEST_MODE:true}

app:
  base-url: ${APP_BASE_URL:http://localhost:8080}
```
(`app.base-url` — новый корень конфигурации, читается напрямую через `@Value` в `PurchaseServiceImpl` либо через маленький `AppProperties`-record, по аналогии с `S3Properties`/`TelegramProperties`.)

### `config/BePaidConfig.java` (по образцу `S3Config.java`)
```java
@Configuration
public class BePaidConfig {
    @Bean
    public RestClient bePaidRestClient(BePaidProperties props) {
        return RestClient.builder()
                .baseUrl("https://checkout.bepaid.by")
                .requestInterceptor(new BasicAuthenticationInterceptor(props.shopId(), props.secretKey()))
                .defaultHeader("Content-Type", "application/json")
                .defaultHeader("Accept", "application/json")
                .defaultHeader("X-API-Version", "2")
                .build();
    }
}
```
`RestClient` — уже транзитивно доступен через `spring-boot-starter-web` (часть `spring-web`), новая зависимость в `build.gradle` не нужна.

---

## `purchase/bepaid/` — клиент bePaid

```java
public record BePaidCheckoutRequest(Checkout checkout) {
    public record Checkout(String transactionType, boolean test, Settings settings, Order order) {}
    public record Settings(String notificationUrl, String successUrl, String declineUrl,
                            String failUrl, String cancelUrl) {}
    public record Order(String currency, long amount, String description, String trackingId) {}
}

public record BePaidCheckoutResponse(Checkout checkout) {
    public record Checkout(String token) {}
}

public record BePaidCheckoutStatusResponse(Checkout checkout) {
    public record Checkout(String token, GatewayResponse gatewayResponse) {}
    public record GatewayResponse(Payment payment) {}
    public record Payment(String uid, String status, long amount, String currency) {}
}

public record BePaidWebhookPayload(Transaction transaction) {
    public record Transaction(String uid, String status, long amount, String currency, String trackingId) {}
}
```
`@JsonNaming(SnakeCaseStrategy.class)` (Jackson) на всех record — поля bePaid в snake_case (`transaction_type`, `notification_url`, `tracking_id`), Java-поля — camelCase.

```java
@Component
public class BePaidClient {
    BePaidCheckoutResponse createCheckout(UUID purchaseId, long amountByn, String description);
    // POST /ctp/api/checkouts, order.trackingId = purchaseId.toString()
    // AppException(BEPAID_REQUEST_FAILED) на любой не-2xx/сетевой сбой

    BePaidCheckoutStatusResponse getCheckoutStatus(String token);
    // GET /ctp/api/checkouts/{token}, для reconcile
}
```

---

## `shared/IdempotencyService.java`
```java
public interface IdempotencyService {
    boolean claim(String key); // true — первый раз (можно обрабатывать), false — уже обработан (пропустить)
}
```
Реализация — один `INSERT ... ON CONFLICT (idempotency_key) DO NOTHING RETURNING id`, `fetchOptional().isPresent()`.

---

## `purchase/service/PurchaseService.java`
```java
public interface PurchaseService {
    InitiatePurchaseResponse initiatePurchase(UUID buyerId, UUID reportId);
    void handleWebhook(String rawBody, String authorizationHeader);
    List<PurchaseDto> getPurchases(UUID buyerId);
}
```

### `PurchaseServiceImpl`

- `initiatePurchase(buyerId, reportId)`:
  1. `requirePublishedReport(reportId)` — джойн `REPORTS`+`CARS` (для `description`), `REPORTS.STATUS.eq(ReportStatus.PUBLISHED.getCode())`, иначе `REPORT_NOT_PUBLISHED`.
  2. Проверить активную покупку того же `buyer_id`+`report_id` (`status IN ('pending','paid')`) — если есть, `PURCHASE_ALREADY_EXISTS`.
  3. `INSERT INTO purchases(report_id, buyer_id, amount_byn=report.priceByn, status='pending') RETURNING id` — короткая транзакция, коммитится сразу (решение №7).
  4. Вне транзакции — `bePaidClient.createCheckout(purchaseId, amountByn, "Отчёт: " + make + " " + model + " " + year)`.
  5. `UPDATE purchases SET bepaid_checkout_token=? WHERE id=?`.
  6. Вернуть `new InitiatePurchaseResponse(purchaseId, "https://checkout.bepaid.by/#/" + token)`.
- `handleWebhook(rawBody, authorizationHeader)` — `@Transactional`:
  1. `verifyBasicAuth(authorizationHeader)` — сравнить с `Base64("shopId:secretKey")` через `MessageDigest.isEqual`, иначе `INVALID_WEBHOOK_SIGNATURE`.
  2. Распарсить `rawBody` в `BePaidWebhookPayload` (Jackson `ObjectMapper`, тело читаем как `String`, не через `@RequestBody`-десериализацию контроллером — см. `IMPLEMENTATION_PLAN.md`, "bePaid вебхуки — читать тело как raw String").
  3. `if (!idempotencyService.claim(transaction.uid())) return;` — уже обработан.
  4. Найти `purchases` по `id = UUID.fromString(transaction.trackingId())` — если не найдено, залогировать и `return` (защитно, чужой/битый вебхук не должен ронять обработчик).
  5. `"successful".equals(status)` → `applySuccessfulPayment(purchase, transaction)`; `"failed"/"expired"` → `UPDATE purchases SET status='failed'`; иные статусы — игнор (лог).
- `applySuccessfulPayment(purchase, transaction)` (приватный):
  1. `UPDATE purchases SET status='paid', paid_at=now() WHERE id=?`.
  2. `payoutService.createPayout(purchase.getId(), report.getInspectorId(), purchase.getAmountByn())`.
  3. `createAccessToken(purchase.getId())`.
  4. `notificationService.notify(EMAIL, buyerEmail, "Оплата прошла успешно, отчёт доступен в приложении")`.
- `createAccessToken(purchaseId)` (приватный) — `randomToken()`/`sha256(...)` (та же пара методов, что уже в `JwtServiceImpl`, здесь — локальная копия либо статические утилиты в `shared/`, дублировать проще, чем тащить `JwtServiceImpl` как зависимость ради двух приватных методов) → `INSERT INTO report_access_tokens(purchase_id, token_hash, expires_at=now()+30d)`.
- `getPurchases(buyerId)` — `SELECT * FROM purchases WHERE buyer_id=? ORDER BY created_at DESC`.

---

## `purchase/service/PayoutService.java`
```java
public interface PayoutService {
    void createPayout(UUID purchaseId, UUID inspectorId, long grossAmountByn);
    void markAsPaid(UUID payoutBatchId, UUID adminId);
}
```
- `createPayout(...)` — `amount = grossAmountByn * 80 / 100` (int-математика, копейки — целые), `INSERT INTO inspector_payouts(purchase_id, inspector_id, amount_byn=amount)` — только начисление, `payout_batch_id` остаётся `NULL`. Уведомления здесь больше нет (решение №8a) — подборщик узнаёт о деньгах один раз, при формировании батча, а не при каждой продаже.
- `markAsPaid(payoutBatchId, adminId)` — `UPDATE payout_batches SET status='paid', paid_at=now() WHERE id=? AND status='pending'`, 0 обновлённых строк → `PAYOUT_NOT_FOUND` (батч уже оплачен или не существует). `adminId` по-прежнему нигде не логируется (в отличие от `moderation_log` у Блока 8) — для payout-аудита отдельного лога в этом блоке не заводим, это не входит в `IMPLEMENTATION_PLAN.md` для Блока 9; если понадобится — добавляется вместе с Блоком 11 контроллером.

---

## `purchase/PayoutBatchScheduler.java` — ежемесячная агрегация начислений (решение №8a)

Тот же паттерн, что `BePaidReconcileService` ниже: отдельный `@Component` с `@Scheduled`, не метод `PayoutService` — сервис остаётся про операции по требованию, периодическая фоновая работа живёт отдельно.

```java
@Component
@RequiredArgsConstructor
public class PayoutBatchScheduler {
    @Scheduled(cron = "0 0 3 1 * *") // 1-е число каждого месяца, 03:00
    @Transactional
    public void createMonthlyBatches() {
        // SELECT DISTINCT inspector_id FROM inspector_payouts WHERE payout_batch_id IS NULL
        // на каждый inspector_id:
        //   amount = SUM(amount_byn) FROM inspector_payouts WHERE inspector_id=? AND payout_batch_id IS NULL
        //   INSERT INTO payout_batches(inspector_id, period_start, period_end, amount_byn=amount, status='pending') RETURNING id
        //   UPDATE inspector_payouts SET payout_batch_id=? WHERE inspector_id=? AND payout_batch_id IS NULL
        //   notificationService.notify(EMAIL, inspectorEmail,
        //       "Начислена выплата за " + <месяц periodStart> + ": " + amount/100.0 + " BYN")
        // period_start/period_end — первый и последний день календарного месяца, предшествующего дате запуска
        // (cron всегда бьёт 1-го числа, поэтому "предыдущий месяц" — это LocalDate.now() минус 1 месяц).
    }
}
```
Прогонять руками в тесте — вызвать `createMonthlyBatches()` напрямую (без ожидания `@Scheduled`), тот же приём, что уже описан для `BePaidReconcileService.reconcile()` ниже.

---

## `purchase/BePaidReconcileService.java`
```java
@Component
@RequiredArgsConstructor
public class BePaidReconcileService {
    @Scheduled(cron = "0 */15 * * * *")
    @Transactional
    public void reconcile() {
        // SELECT * FROM purchases WHERE status='pending' AND created_at < now() - interval '1 hour'
        //   AND bepaid_checkout_token IS NOT NULL
        // на каждую — bePaidClient.getCheckoutStatus(token), тот же idempotencyService.claim(payment.uid())
        // перед применением "successful" — иначе гонка с параллельно пришедшим настоящим вебхуком
        // задвоит payout/access-token.
    }
}
```
Прогонять руками в тесте — вызвать `reconcile()` напрямую (без ожидания `@Scheduled`), как обычный бин-метод.

---

## Контроллеры

```
POST /purchases            PurchaseController.initiatePurchase   { reportId } -> InitiatePurchaseResponse
GET  /purchases             PurchaseController.getPurchases       -> List<PurchaseDto>
POST /webhooks/bepaid       BePaidWebhookController.handle         raw String body + Authorization header -> 200/401
```
`PurchaseController` — под `defaultChain`, `@AuthenticationPrincipal UUID buyerId` (та же схема, что `CarController.createReport`). `BePaidWebhookController` — публичный маршрут (решение №10/11), читает `@RequestBody String rawBody` и `@RequestHeader("Authorization") String authHeader` напрямую.

---

## `config/SecurityConfig.java` — одна правка

В `defaultChain` (Блок 1) добавить перед `.anyRequest().authenticated()`:
```java
.requestMatchers("/webhooks/**").permitAll()
```

---

## DTO (`purchase/dto/`)

```java
public record InitiatePurchaseRequest(@NotNull UUID reportId) {}
public record InitiatePurchaseResponse(UUID purchaseId, String redirectUrl) {}
public record PurchaseDto(UUID id, UUID reportId, Long amountByn, String status,
                           OffsetDateTime createdAt, OffsetDateTime paidAt) {}
```

---

## Тесты

Новый `src/test/java/by/marketplace/purchase/PurchaseFlowTest.java extends AbstractIntegrationTest`, `BePaidClient` — `@MockitoBean` (тот же приём, что `AvByParser` в `ModerationFlowTest` — сеть в тестах недоступна и не нужна, важна только форма ответа).

Предлагаемый рефакторинг фикстур (по вкусу при реализации): вынести уже дважды написанный путь "создать отчёт → заполнить секции → залить видео → conclusion → submit → **approve админом**" из `ModerationFlowTest` в общий `utils/ReportFixtures` — по тому же принципу, что уже есть `utils/InspectorUtils` для Telegram-данных. `PurchaseFlowTest` нужен именно `published`-отчёт (на шаг дальше, чем `pending_review` у `ModerationFlowTest`).

Сценарии:
- `POST /purchases` на отчёт не в `published` → `409 REPORT_NOT_PUBLISHED`.
- `POST /purchases` на `published`-отчёт (`BePaidClient` мокнут: `createCheckout` возвращает фиктивный `token`) → `200`, `purchases` содержит строку `status='pending'`, `bepaid_checkout_token` совпадает с мокнутым, `redirectUrl` оканчивается на этот токен.
- Повторный `POST /purchases` тем же покупателем, пока первая покупка ещё `pending` → `409 PURCHASE_ALREADY_EXISTS`.
- `POST /webhooks/bepaid` с корректным Basic Auth и `transaction.status="successful"`, `tracking_id` = `purchaseId` → `200`; в БД `purchases.status='paid'`, `paid_at` проставлен, `inspector_payouts` — одна строка-начисление на 80% суммы (`payout_batch_id IS NULL`), `report_access_tokens` — одна строка; `TestNotificationSender` зафиксировал сообщение покупателю. Подборщику в этот момент уведомления быть не должно (решение №8a — оно откладывается до батча).
- Тот же вебхук отправлен повторно (тот же `transaction.uid`) → `200`, но **без** второй строки в `inspector_payouts`/`report_access_tokens` и без повторных уведомлений — доказывает работу `IdempotencyService.claim`.
- `POST /webhooks/bepaid` с неверным Basic Auth → `401 INVALID_WEBHOOK_SIGNATURE`, `purchases.status` не изменился.
- `POST /webhooks/bepaid` с `tracking_id`, которого нет в `purchases` → `200` (проглочен, залогирован), никаких побочных эффектов.
- `GET /purchases` — возвращает только покупки текущего покупателя (создать вторую покупку от другого `buyer_id` напрямую через `DSLContext`, убедиться что она не попала в ответ).
- `BePaidReconcileService.reconcile()` — вызван напрямую (не через `@Scheduled`) на `pending`-покупке с `created_at` состаренным `UPDATE`-ом на 2 часа назад; `BePaidClient.getCheckoutStatus(...)` замокан на `"successful"` → после вызова `purchases.status='paid'` (тот же путь `applySuccessfulPayment`, что и у вебхука).
- `PayoutBatchScheduler.createMonthlyBatches()` — вызван напрямую после двух успешных покупок у одного подборщика (два разных отчёта/покупателя) → создаётся одна строка `payout_batches` на сумму двух начислений; обе строки `inspector_payouts` получают её `payout_batch_id`; `TestNotificationSender` зафиксировал ровно одно сообщение подборщику (не два).
- Повторный вызов `createMonthlyBatches()` сразу после первого → новых `payout_batches` не появляется (нет строк `inspector_payouts` с `payout_batch_id IS NULL`), повторных уведомлений нет.
- `PayoutService.markAsPaid(batchId, adminId)` на `pending`-батче → `payout_batches.status='paid'`, `paid_at` проставлен.
- `PayoutService.markAsPaid(...)` на уже оплаченном или несуществующем id → `404 PAYOUT_NOT_FOUND`.

---

## Порядок реализации (чтобы компилировалось на каждом шаге)

1. Миграция `V009` → `./gradlew flywayMigrate generateJooq` → `compileJava`.
2. Новые `ErrorCode`.
3. `config/BePaidProperties.java` + `app.base-url`/`bepaid.test-mode` в `application.yml` + `config/BePaidConfig.java` (бин `RestClient`).
4. `purchase/bepaid/` — DTO (`BePaidCheckoutRequest`/`Response`/`StatusResponse`/`WebhookPayload`) + `BePaidClient` — компилировать, юнит-тест на сериализацию DTO в нужный snake_case JSON (без сети).
5. `shared/IdempotencyService` + impl.
6. `purchase/dto/*`.
7. `purchase/service/PurchaseService`/`PurchaseServiceImpl` — по методу (`initiatePurchase` → `handleWebhook` → `getPurchases`), компилировать после каждого.
8. `purchase/service/PayoutService`/`PayoutServiceImpl` + `purchase/PayoutBatchScheduler` (ежемесячная агрегация начислений в батчи, решение №8a).
9. `purchase/PurchaseController` + `purchase/BePaidWebhookController` + правка `SecurityConfig.defaultChain`.
10. `purchase/BePaidReconcileService`.
11. (опционально) вынести `utils/ReportFixtures` из `ModerationFlowTest`.
12. `PurchaseFlowTest`.
13. `./gradlew compileJava compileTestJava` после каждого шага; `./gradlew test` — вне sandbox-сессии (как и в предыдущих блоках, Docker/Testcontainers здесь недоступны).
