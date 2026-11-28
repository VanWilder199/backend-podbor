# Block 11 — Admin панель (верификация подборщиков + управление выплатами)

## Контекст

Блок 9 (`PLAN_BEPAID.md`) и Блок 8 (`PLAN_MODERATION.md`) уже реализованы. У `inspectors` есть колонка `status` (`V004__inspector.tables.sql:16`, `TEXT NOT NULL DEFAULT 'pending'`), но её **никто не читает и не меняет** — ни один `WHERE`/`if` по всему `src/main/java` не ссылается на `INSPECTORS.STATUS`. Подборщик регистрируется (`InspectorServiceImpl.register`) и сразу может создавать отчёты (`POST /inspector/reports`) вне зависимости от статуса — верификации нет вообще, "pending" ничего не блокирует.

Аналогично `payout_batches` (создаётся `PayoutBatchScheduler`, Блок 9) и `PayoutService.markAsPaid(payoutBatchId, adminId)` — метод сервиса уже существует и работает (`PayoutServiceImpl.java:26`), но HTTP-эндпоинта для админа нет: `payout_batches` копится в БД, но администратор не может ни увидеть список к оплате, ни отметить батч оплаченным иначе как через SQL напрямую.

Из `IMPLEMENTATION_PLAN.md` (Блок 11):
- Расширить `inspector/InspectorService.java`: `verifyInspector`, `banInspector`, `listPendingInspectors`.
- Добавить в `inspector/InspectorController.java`: `GET /admin/inspectors?status=pending`, `POST /admin/inspectors/{id}/verify`, `POST /admin/inspectors/{id}/ban`.
- `purchase/PayoutController.java`: `GET /admin/payouts?status=pending`, `POST /admin/payouts/{id}/pay`.

**Не входит в этот блок:** сам процесс выплаты (банковский перевод/ERIP) — вне рамок приложения вообще (см. `PLAN_BEPAID.md`, вводная часть, пункт 3). `markAsPaid` только помечает факт в БД.

---

## Гочи, найденные при разборе текущего кода

1. **`IMPLEMENTATION_PLAN.md` предлагает добавить `/admin/inspectors/**` эндпоинты прямо в существующий `inspector/InspectorController.java` — это не скомпилируется так, как написано.** У класса стоит `@RequestMapping("/inspector")` (`InspectorController.java:19`), и Spring склеивает префикс класса с путём метода: метод с `@GetMapping("/admin/inspectors")` внутри этого класса получит реальный путь `/inspector/admin/inspectors`, а не `/admin/inspectors`. Плюс этот контроллер физически стоит под `inspectorChain` (`securityMatcher("/inspector/**")`, `SecurityConfig.java:31`) — Telegram-авторизация, не JWT админа. Смешать в одном классе Telegram-эндпоинты подборщика и JWT-эндпоинты администратора нельзя технически (два разных `SecurityFilterChain` матчат по URL, не по контроллеру).
   **Решение:** новый класс `inspector/controller/AdminInspectorController.java`, `@RequestMapping("/admin/inspectors")` — тогда путь матчится `adminChain` (`securityMatcher("/admin/**")`, `hasRole("ADMIN")`, `SecurityConfig.java:41-53`) автоматически, без правок `SecurityConfig`. Сервисный слой (`InspectorService`) расширяем как и предполагает план — просто контроллер, который его вызывает, не тот, что для Telegram.
2. **`purchase/PayoutController.java` — без изменений `SecurityConfig`, по той же причине.** Путь `/admin/payouts/**` уже покрыт `adminChain`. Ровно тот же приём, что уже применён в Блоке 9 к вебхуку (`PLAN_BEPAID.md`, решение №10) — публичный/защищённый маршрут определяется префиксом URL, не пакетом класса.
3. **Никакой новой Flyway-миграции в этом блоке не нужно.** И `inspectors.status`, и `payout_batches` со всеми нужными колонками (`status`, `paid_at`) уже существуют (`V004`, `V009`). Это отличает Блок 11 от Блоков 5/9 — там миграции были центральной частью работы, здесь — чисто сервисно-контроллерный блок.
4. **Верификация/бан сейчас ни на что не влияют — это единственная содержательная не-CRUD часть блока.** Если просто добавить `verify`/`ban`, меняющие `status`, но ничего не проверяющие эту колонку при создании отчёта — фича будет "для галочки": забаненный подборщик как ни в чём не бывало продолжит слать `POST /inspector/reports`. `IMPLEMENTATION_PLAN.md` прямо об этом не говорит, но без этой проверки `banInspector` не имеет смысла как бизнес-функция. Решение зафиксировано ниже (решение №4).

---

## Зафиксированные решения

1. **Состояния `inspectors.status`: `pending → verified`, `pending/verified → banned`.** Обратных переходов (`banned → verified`, повторный `verified → verified`) в этом блоке нет — не требуются `IMPLEMENTATION_PLAN.md`, и для MVP разбана вручную через SQL достаточно (тот же принцип, что и с реальной выплатой в Блоке 9 — не всё обязано иметь API). `verifyInspector` работает только если текущий статус `pending` (иначе `INSPECTOR_NOT_PENDING`, 409). `banInspector` работает, если текущий статус не `banned` (иначе `INSPECTOR_ALREADY_BANNED`, 409) — т.е. можно забанить и `pending`, и `verified` подборщика.
2. **Guard-методы в `InspectorServiceImpl` по тому же паттерну, что уже в `ModerationServiceImpl`** (`requireExistingReport`/`requireNotDeleted`/`requirePendingReview` → здесь `requireInspector`/`requirePendingInspector`/`requireNotBanned`) — работают с `InspectorsRecord` (не с DTO), бросают `AppException` на невалидном переходе, вызывающий код (`verifyInspector`/`banInspector`) вызывает guard, потом `UPDATE`, потом уведомление. Ничего принципиально нового относительно уже написанного кода Блока 8.
3. **Причина бана (`reasonText`) — не персистится, используется только в тексте уведомления.** В `moderation_log` есть колонка `reason`, но `moderation_log.report_id NOT NULL REFERENCES reports(id)` — эта таблица физически про отчёты, не про подборщиков, переиспользовать её для бана нельзя без нового FK-варианта. Заводить отдельную таблицу-журнал ради одной колонки, которую больше никто не читает — не по плану (`IMPLEMENTATION_PLAN.md` про аудит-лог бана вообще не говорит) и напоминает YAGN­I-решение уже принятое в `PLAN_BEPAID.md` (№9 — `markAsPaid` тоже никуда не логирует `adminId`). Если понадобится история банов — отдельная маленькая миграция позже, не блокирует этот блок.
4. **Новая проверка (не из `IMPLEMENTATION_PLAN.md`, но необходимая, чтобы бан работал по смыслу — см. гочу №4): `POST /inspector/reports` отказывает забаненному подборщику.** Место проверки — `InspectorController.reports()`, сразу после `inspectorService.findByTelegramId(...)` (там уже есть `InspectorDto.status()`, второй запрос в БД не нужен): `if ("banned".equals(inspector.status())) throw new AppException(ErrorCode.INSPECTOR_BANNED);`. `status=pending` не блокируется — план не просит запрещать "ещё не проверенным" подборщикам работать, только явно забаненным. `GET /inspector/` и `POST /inspector/register` не трогаем — банned-подборщик должен видеть свой статус, иначе он не поймёт, что произошло.
5. **`listInspectors(status)` — один метод с опциональным фильтром, а не отдельный `listPendingInspectors()`, как в `IMPLEMENTATION_PLAN.md`.** Эндпоинт по плану — `GET /admin/inspectors?status=pending`, то есть фильтр параметризован query-параметром, а не зашит в название метода; `status=null` (параметр не передан) — вернуть все. Один универсальный метод проще, чем плодить `listPendingInspectors`/`listVerifiedInspectors`/... по мере появления новых статусов.
6. **`PayoutService.listBatches(status)` — тем же приёмом**, добавляется в уже существующий интерфейс (`purchase/service/PayoutService.java`) рядом с `createPayout`/`markAsPaid`. `PayoutController` — новый класс в `purchase/controller/` (там уже `PurchaseController`, `BePaidWebhookController` — та же папка, тот же bounded context, что зафиксировано в `PLAN_BEPAID.md`, решение №1).
7. **`PayoutBatchDto` джойнит `inspectors` за имя/email**, тем же приёмом, что `ModerationQueueItemDto` джойнит `cars` за VIN/make/model (`ModerationServiceImpl.getQueue()`) — админу в списке к оплате нужно видеть, кому платить, а не только `inspector_id`-UUID.

---

## Новые `ErrorCode`

| Код | HTTP | Когда |
|---|---|---|
| `INSPECTOR_NOT_PENDING` | 409 | `verifyInspector` вызван на подборщике не в статусе `pending` |
| `INSPECTOR_ALREADY_BANNED` | 409 | `banInspector` вызван на уже забаненном подборщике |
| `INSPECTOR_BANNED` | 403 | забаненный подборщик вызывает `POST /inspector/reports` |

`INSPECTOR_NOT_FOUND` и `PAYOUT_NOT_FOUND` уже существуют (Блоки 3 и 9) — переиспользуются как есть.

---

## `inspector/service/InspectorService.java` — расширение

```java
public interface InspectorService {
    InspectorDto findByTelegramId(long telegramUserId);
    InspectorDto register(TelegramUser telegramUser, RegisterInspectorRequest req);

    List<InspectorDto> listInspectors(String status);           // null -> все
    InspectorDto verifyInspector(UUID inspectorId, UUID adminId);
    InspectorDto banInspector(UUID inspectorId, UUID adminId, String reasonText);
}
```

### `InspectorServiceImpl` — новые методы

```java
@Override
public List<InspectorDto> listInspectors(String status) {
    Condition condition = status == null ? DSL.noCondition() : INSPECTORS.STATUS.eq(status);

    return dsl.selectFrom(INSPECTORS)
            .where(condition)
            .orderBy(INSPECTORS.CREATED_AT.desc())
            .fetch(mapper::toDto);
}

@Override
@Transactional
public InspectorDto verifyInspector(UUID inspectorId, UUID adminId) {
    InspectorsRecord inspector = requirePendingInspector(inspectorId);

    dsl.update(INSPECTORS)
            .set(INSPECTORS.STATUS, "verified")
            .where(INSPECTORS.ID.eq(inspectorId))
            .execute();

    notificationSender.notify(Channel.EMAIL, inspector.getEmail(),
            "Ваш аккаунт подборщика подтверждён");

    return findByTelegramId(inspector.getTelegramUserId()); // перечитать с новым статусом
}

@Override
@Transactional
public InspectorDto banInspector(UUID inspectorId, UUID adminId, String reasonText) {
    InspectorsRecord inspector = requireNotBanned(inspectorId);

    dsl.update(INSPECTORS)
            .set(INSPECTORS.STATUS, "banned")
            .where(INSPECTORS.ID.eq(inspectorId))
            .execute();

    notificationSender.notify(Channel.EMAIL, inspector.getEmail(),
            "Ваш аккаунт подборщика заблокирован: " + reasonText);

    return findByTelegramId(inspector.getTelegramUserId());
}

private InspectorsRecord requireInspector(UUID id) {
    InspectorsRecord inspector = dsl.selectFrom(INSPECTORS)
            .where(INSPECTORS.ID.eq(id))
            .fetchOne();

    if (inspector == null) {
        throw new AppException(ErrorCode.INSPECTOR_NOT_FOUND);
    }
    return inspector;
}

private InspectorsRecord requirePendingInspector(UUID id) {
    InspectorsRecord inspector = requireInspector(id);
    if (!"pending".equals(inspector.getStatus())) {
        throw new AppException(ErrorCode.INSPECTOR_NOT_PENDING);
    }
    return inspector;
}

private InspectorsRecord requireNotBanned(UUID id) {
    InspectorsRecord inspector = requireInspector(id);
    if ("banned".equals(inspector.getStatus())) {
        throw new AppException(ErrorCode.INSPECTOR_ALREADY_BANNED);
    }
    return inspector;
}
```
`findByTelegramId(inspector.getTelegramUserId())` для перечитывания после `UPDATE` — тот же приём, что уже используется в `register()` (там `RETURNING` из `INSERT`, тут проще перечитать целиком, чем городить `RETURNING` на `UPDATE` ради одного поля). Новая зависимость конструктора — `NotificationSender notificationSender` (уже используется в `ModerationServiceImpl` тем же способом).

`DSL.noCondition()` — статический импорт `org.jooq.impl.DSL.noCondition`, jOOQ-условие, которое ничего не фильтрует (`WHERE TRUE`), стандартный приём для опционального фильтра без ветвления запроса на два разных builder'а.

---

## `inspector/controller/AdminInspectorController.java` — новый класс

```java
@RestController
@RequestMapping("/admin/inspectors")
@RequiredArgsConstructor
public class AdminInspectorController {

    private final InspectorService inspectorService;

    @GetMapping
    public ResponseEntity<List<InspectorDto>> list(@RequestParam(required = false) String status) {
        return ResponseEntity.ok(inspectorService.listInspectors(status));
    }

    @PostMapping("/{id}/verify")
    public ResponseEntity<InspectorDto> verify(
            @PathVariable UUID id,
            @AuthenticationPrincipal UUID adminId
    ) {
        return ResponseEntity.ok(inspectorService.verifyInspector(id, adminId));
    }

    @PostMapping("/{id}/ban")
    public ResponseEntity<InspectorDto> ban(
            @PathVariable UUID id,
            @AuthenticationPrincipal UUID adminId,
            @Valid @RequestBody BanInspectorRequest body
    ) {
        return ResponseEntity.ok(inspectorService.banInspector(id, adminId, body.reasonText()));
    }
}
```
Новый DTO `inspector/dto/BanInspectorRequest.java`:
```java
public record BanInspectorRequest(@NotBlank String reasonText) {}
```
(`reasonText`, не `reason` — так же называется поле в `DeleteReportRequest`/`ReviseReportRequest`, Блок 8.)

И правка `InspectorController.reports()` (решение №4):
```java
@PostMapping("/reports")
ResponseEntity<CreateReportResponse> reports(...) {
    var inspector = inspectorService.findByTelegramId(telegramUser.id());
    if ("banned".equals(inspector.status())) {
        throw new AppException(ErrorCode.INSPECTOR_BANNED);
    }
    var cardId = carService.findOrCreateByUrl(request.avbyUrl());
    var createReport = reportService.createReport(inspector.id(), cardId);
    return ResponseEntity.ok(new CreateReportResponse(createReport));
}
```

---

## `purchase/service/PayoutService.java` — расширение

```java
public interface PayoutService {
    void createPayout(UUID purchaseId, UUID inspectorId, long grossAmountByn);
    void markAsPaid(UUID payoutBatchId, UUID adminId);
    List<PayoutBatchDto> listBatches(String status); // null -> все
}
```

### `PayoutServiceImpl.listBatches`
```java
@Override
public List<PayoutBatchDto> listBatches(String status) {
    Condition condition = status == null ? DSL.noCondition() : PAYOUT_BATCHES.STATUS.eq(status);

    return dsl.select(PAYOUT_BATCHES.ID, PAYOUT_BATCHES.INSPECTOR_ID,
                    INSPECTORS.FULL_NAME, INSPECTORS.EMAIL,
                    PAYOUT_BATCHES.PERIOD_START, PAYOUT_BATCHES.PERIOD_END,
                    PAYOUT_BATCHES.AMOUNT_BYN, PAYOUT_BATCHES.STATUS,
                    PAYOUT_BATCHES.CREATED_AT, PAYOUT_BATCHES.PAID_AT)
            .from(PAYOUT_BATCHES)
            .join(INSPECTORS).on(PAYOUT_BATCHES.INSPECTOR_ID.eq(INSPECTORS.ID))
            .where(condition)
            .orderBy(PAYOUT_BATCHES.CREATED_AT.desc())
            .fetch(r -> new PayoutBatchDto(
                    r.get(PAYOUT_BATCHES.ID),
                    r.get(PAYOUT_BATCHES.INSPECTOR_ID),
                    r.get(INSPECTORS.FULL_NAME),
                    r.get(INSPECTORS.EMAIL),
                    r.get(PAYOUT_BATCHES.PERIOD_START),
                    r.get(PAYOUT_BATCHES.PERIOD_END),
                    r.get(PAYOUT_BATCHES.AMOUNT_BYN),
                    r.get(PAYOUT_BATCHES.STATUS),
                    r.get(PAYOUT_BATCHES.CREATED_AT),
                    r.get(PAYOUT_BATCHES.PAID_AT)));
}
```

## `purchase/dto/PayoutBatchDto.java` — новый
```java
public record PayoutBatchDto(
        UUID id, UUID inspectorId, String inspectorName, String inspectorEmail,
        LocalDate periodStart, LocalDate periodEnd, Long amountByn, String status,
        OffsetDateTime createdAt, OffsetDateTime paidAt) {}
```

## `purchase/controller/PayoutController.java` — новый класс
```java
@RestController
@RequestMapping("/admin/payouts")
@RequiredArgsConstructor
public class PayoutController {

    private final PayoutService payoutService;

    @GetMapping
    public ResponseEntity<List<PayoutBatchDto>> list(@RequestParam(required = false) String status) {
        return ResponseEntity.ok(payoutService.listBatches(status));
    }

    @PostMapping("/{id}/pay")
    public ResponseEntity<Void> pay(@PathVariable UUID id, @AuthenticationPrincipal UUID adminId) {
        payoutService.markAsPaid(id, adminId);
        return ResponseEntity.ok().build();
    }
}
```
`markAsPaid` уже кидает `PAYOUT_NOT_FOUND` при 0 обновлённых строк (`PayoutServiceImpl.java`, реализовано в Блоке 9) — контроллер ничего дополнительно не проверяет.

---

## `config/SecurityConfig.java`

**Без изменений.** Оба новых контроллера матчатся уже существующим `adminChain` (`securityMatcher("/admin/**")`, `SecurityConfig.java:41`) — тем же способом, каким уже работает `ModerationController` под `/admin/reports/**`.

---

## Тесты

Общий хелпер `adminHeaders()` (логин через `/admin/auth/login` + TOTP-код) сейчас продублирован один раз в `ModerationFlowTest.java:129`. С этим блоком появится 2-я и 3-я копия — самое время вынести в `utils/AdminTestUtils.java` (по тому же принципу, что уже есть `utils/InspectorUtils.java`):
```java
public static HttpHeaders adminHeaders(TestRestTemplate restTemplate, String email, String password, String totpSecret) throws CodeGenerationException { ... }
```
Опционально — можно оставить как есть и добить копипастой, если не хочется трогать уже написанный `ModerationFlowTest`.

### `AdminInspectorFlowTest` (новый, пакет `by.marketplace.admin` — рядом с `ModerationFlowTest`, тот же принцип группировки "тесты admin-эндпоинтов")

- `GET /admin/inspectors?status=pending` → возвращает только `pending`-подборщиков (завести одного `pending` + одного `verified` напрямую через `DSLContext`, проверить что в ответе только первый).
- `POST /admin/inspectors/{id}/verify` на `pending` → `200`, в БД `status='verified'`, `TestNotificationSender` зафиксировал сообщение на email подборщика.
- Повторный `POST /admin/inspectors/{id}/verify` (уже `verified`) → `409 INSPECTOR_NOT_PENDING`.
- `POST /admin/inspectors/{id}/ban` с `{ reasonText }` на `pending` или `verified` → `200`, `status='banned'`, уведомление содержит `reasonText`.
- Повторный `POST /admin/inspectors/{id}/ban` (уже `banned`) → `409 INSPECTOR_ALREADY_BANNED`.
- `POST /admin/inspectors/{несуществующий-id}/verify` → `404 INSPECTOR_NOT_FOUND`.
- JWT с ролью `BUYER` на `/admin/inspectors` → `403` (проверка `adminChain.hasRole("ADMIN")`, тот же паттерн, что уже есть в `ModerationFlowTest` для `buyerHeaders()`).
- Интеграционный сценарий поверх Telegram-флоу: забаненный подборщик → `POST /inspector/reports` (Telegram HMAC-заголовки через `InspectorUtils`) → `403 INSPECTOR_BANNED`; `GET /inspector/` тому же подборщику — всё ещё `200` (профиль виден).

### `PayoutBatchAdminFlowTest` (новый, пакет `by.marketplace.purchase` — рядом с `PurchaseFlowTest`)

- Фикстура: провести покупку до `paid` (как в `PurchaseFlowTest`) → вызвать `PayoutBatchScheduler.createMonthlyBatches()` напрямую → в БД одна строка `payout_batches` со `status='pending'`.
- `GET /admin/payouts?status=pending` → возвращает эту строку, `inspectorName`/`inspectorEmail` заполнены корректно.
- `POST /admin/payouts/{id}/pay` → `200`, `payout_batches.status='paid'`, `paid_at` проставлен.
- Повторный `POST /admin/payouts/{id}/pay` на том же id → `404 PAYOUT_NOT_FOUND`.
- JWT с ролью `BUYER` на `/admin/payouts` → `403`.

---

## Порядок реализации (чтобы компилировалось на каждом шаге)

1. Новые `ErrorCode` (`INSPECTOR_NOT_PENDING`, `INSPECTOR_ALREADY_BANNED`, `INSPECTOR_BANNED`).
2. `inspector/dto/BanInspectorRequest.java`.
3. `InspectorService`/`InspectorServiceImpl` — по методу (`listInspectors` → `verifyInspector` → `banInspector`), компилировать после каждого. Добавить зависимость `NotificationSender` в конструктор `InspectorServiceImpl`.
4. `inspector/controller/AdminInspectorController.java`.
5. Правка `InspectorController.reports()` — проверка `INSPECTOR_BANNED`.
6. `purchase/dto/PayoutBatchDto.java`.
7. `PayoutService`/`PayoutServiceImpl.listBatches`.
8. `purchase/controller/PayoutController.java`.
9. (опционально) `utils/AdminTestUtils.adminHeaders(...)`.
10. `AdminInspectorFlowTest`.
11. `PayoutBatchAdminFlowTest`.
12. `./gradlew compileJava compileTestJava` после каждого шага; `./gradlew test` — вне sandbox-сессии (Testcontainers недоступны).
