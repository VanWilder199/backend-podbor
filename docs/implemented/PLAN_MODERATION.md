# Block 8 — модерация отчётов

## Контекст

Блок 7 умеет довести отчёт до `status='pending_review'` (`submitForModeration`) — и на этом всё, дальше отчёт застревает навсегда: одобрить/вернуть на доработку/удалить его физически нечем. Блок 2 (`PLAN_ADMIN_AUTH.md`) даёт роль `ADMIN` в JWT и защищённый `adminChain` (`/admin/**`, `hasRole("ADMIN")`) — этот блок на нём и строится, никаких новых security-правок не нужно, `/admin/reports/**` уже попадает под существующий чейн.

Из `IMPLEMENTATION_PLAN.md`: очередь для admin, `approve`/`requestRevision`/`delete`, уведомление всем ожидающим из `report_requests` при публикации. Блок 11 (админ-панель верификации подборщиков/payouts) и Блок 9 (платежи) сюда не входят — они следующие после этого блока.

Пишу план **до** того, как реализован Блок 2 — это нормально, порядок разработки (сперва Блок 2, потом этот) не меняется, план просто фиксирует решения заранее, как и раньше.

---

## Зафиксированные решения

1. **Новый пакет `admin/`, а не `auth/`.** `AdminAuthService`/`AdminAuthController` (Блок 2) — чистая аутентификация, живут в `auth/`, это не меняется. Модерация — бизнес-логика над отчётами, требующая роль `ADMIN`; по аналогии с тем, как бизнес-сервисы подборщика (`InspectorService`, `MediaService`) лежат в `inspector/service`+`inspector/controller`, а не в месте, где определён `TelegramAuthFilter`, — заводим `admin/service/ModerationService.java`, `admin/service/impl/ModerationServiceImpl.java`, `admin/controller/ModerationController.java`, `admin/dto/*`.
2. **`getReport` для админа — отдельный метод сервиса, не переиспользование inspector-варианта с фиктивным `inspectorId`.** `ReportService.getReport(reportId, inspectorId)` специально бросает `REPORT_ACCESS_DENIED`, если `inspector_id` отчёта не совпадает с переданным — это ровно то поведение, которое админу не нужно (он должен видеть **любой** чужой отчёт). Пробрасывать туда `report.getInspectorId()` как бы "подделывая" владельца — плохой обходной путь: код станет нечитаемым и сломается при первой же правке ownership-проверки. Вместо этого — новый метод `ReportService.getReportForModeration(UUID reportId)` без ownership-проверки вообще (только "существует ли отчёт"). Общая с `getReport` тяжёлая логика сборки `ReportDto` (7+ join'ов и группировок в Java, уже написанная в Блоке 7) выносится в приватный `buildReportDto(ReportsRecord report)` — оба публичных метода дергают его после своей guard-проверки.
3. **`requireEditableReport` (Блок 7) расширяется:** сейчас — `"draft".equals(status)`, после этого блока — `Set.of("draft", "revision_required").contains(status)`. Без этой правки статус `revision_required`, который заводит этот блок, был бы тупиком: `requestRevision` перевёл бы отчёт в `revision_required`, а `updateSection`/`updateConclusion`/`submitForModeration` тут же отказывали бы с `REPORT_NOT_EDITABLE`, и подборщик не смог бы внести правки. Это единственная точка, которую этот блок трогает в уже слитом коде Блока 7 (`car/service/impl/ReportServiceImpl.java`) — намеренно точечно, не переписывая остальное.
4. **Soft delete — только через `reports.deleted_at`, без смены `status`.** Ровно так, как зафиксировано в "Нетривиальных моментах" `IMPLEMENTATION_PLAN.md`. `requireOwnedReport` (Блок 7, используется `getReport`/`updateSection`/`updatePaintMeasurements`/`updateConclusion`/`submitForModeration` — то есть весь inspector-facing API) получает `.and(REPORTS.DELETED_AT.isNull())` в свой `SELECT` — одна правка в одном месте достаточно, чтобы удалённый отчёт стал невидим/нередактируем для подборщика везде разом, без отдельных проверок в каждом методе. Админский `getReportForModeration`/история — наоборот, **не** фильтруют `deleted_at`: удалённый отчёт должен оставаться виден в админке для аудита (кто и почему его удалил).
5. **`version_no` в этом блоке не трогаем**, хотя в `IMPLEMENTATION_PLAN.md` про `approve` написано "инкремент `version_no`". Инкремент имел бы смысл только вместе с механизмом "после публикации подборщик может открыть новую версию отчёта с копией контента" — а такого механизма нет и в этом блоке не появляется (Блок 7 запрещает редактирование всего, что не `draft`/`revision_required`, без понятия "черновик следующей версии"). Инкрементировать счётчик без единой другой записи, которая бы отличала "версию 2" от "версии 1", — менять число ради самого числа. Явный `// TODO` в коде `approve`: ввести версионирование, когда появится реальный флоу пере-публикации (не раньше Блока 9, где и так должна появиться `version_no`-логика — см. `IMPLEMENTATION_PLAN.md`, зависимости Блока 9).
6. **`NotificationSender` получает один новый метод** — `notify(Channel channel, String destination, String message)`. Существующие `send(channel, destination, code)`/`sendOtpAsync(...)` — семантически "отправить OTP-код" (и лог внутри буквально пишет `"Sending OTP to..."`), для "отчёт одобрен"/"есть правки: {reason}" это не подходит по смыслу, даже если сигнатура технически позволила бы. Второй метод с обычным текстовым сообщением — минимальное расширение интерфейса, не переписывающее OTP-flow Блока 1. Полноценный `NotificationService` с именованными бизнес-методами (`sendModerationResult`, ...) и таблицей `notifications` для истории отправок, которые были в самой первой версии `IMPLEMENTATION_PLAN.md` (Блок 4) — не строим: для нужд этого блока хватает одного универсального метода, `moderation_log` уже даёт нужный аудит "кто/когда/что решил", отдельная таблица под "что именно ушло по email" — самостоятельная фича не этого блока.
7. **Уведомление покупателей об публикации — без ссылки на отчёт.** `report_access_tokens`/покупок ещё нет (Блок 9), поэтому "отчёт готов" на этом этапе — просто текстовое уведомление на `report_requests.email` ("зайдите в приложение"), без диплинка на конкретный отчёт. `IMPLEMENTATION_PLAN.md`-формулировка `sendReportPublished(email, reportId, accessToken)` предполагает токен, которого физически не существует — `// TODO` расширить сообщение ссылкой, когда Блок 12 (просмотр по токену) будет готов.
8. **`report_requests.email` считается всегда заполненным** — `CreateReportRequestDto.email()` уже помечен `@NotBlank @Email` (Блок 5), так что фильтровать `NULL`/пустые строки при рассылке не нужно, хотя в схеме колонка формально nullable.
9. **`DELETE /admin/reports/{id}` и `POST .../revise` не ограничены статусом `pending_review` одинаково.** `approve`/`requestRevision` требуют строго `pending_review` (иначе непонятно, что вообще одобряется/возвращается на доработку — `409 REPORT_NOT_PENDING_REVIEW`). `delete` — разрешён из любого статуса, кроме уже удалённого (`409 REPORT_ALREADY_DELETED` при повторном вызове): у админа должна быть возможность снять с публикации уже `published`-отчёт, если проблема вскрылась позже, не только черновик из очереди.
10. **Очередь модерации возвращает не `ReportDto`, а лёгкий `ModerationQueueItemDto`.** Полная сборка (секции/пункты/фото/замеры) через `getReportForModeration` для *каждой строки* списка была бы N+1 по сути (тяжёлая сборка ради значений, которые в списке не показываются). Список — один плоский `SELECT` с `JOIN cars` (только `vin`/`make`/`model`/`year`, чтобы админ видел, что за машина, не переходя в карточку), полная детализация — только по клику через `GET /admin/reports/{id}`.

---

## Новые технические приёмы — что это и зачем

### A. Общий приватный `buildReportDto` вместо копипасты между inspector- и admin-версией `getReport`

```java
@Override
public ReportDto getReport(UUID reportId, UUID inspectorId) {
    ReportsRecord report = requireOwnedReport(reportId, inspectorId);
    return buildReportDto(report);
}

@Override
public ReportDto getReportForModeration(UUID reportId) {
    ReportsRecord report = dslContext.selectFrom(REPORTS)
            .where(REPORTS.ID.eq(reportId))
            .fetchOne();
    if (report == null) throw new AppException(ErrorCode.REPORT_NOT_FOUND);
    return buildReportDto(report);
}

private ReportDto buildReportDto(ReportsRecord report) {
    // весь код сборки секций/items/media/measurements/stopFactors,
    // который сейчас лежит в теле getReport после requireOwnedReport(...) — без изменений, просто вырезан в отдельный метод
}
```
Guard-проверка (кто вправе смотреть) и сборка DTO (что вернуть) — две независимые вещи; раньше они были слиты в одном методе, потому что ownership-проверка была единственной. Как только появляется второй "смотрящий" с другими правилами доступа (админ), разделение оправдано — иначе пришлось бы дублировать ~80 строк сборки.

### B. `fetch(RecordMapper)` вместо `fetchInto(...)` при джойне таблиц с одинаковыми именами колонок

Для очереди модерации джойним `reports` и `cars` — у обеих есть колонка `id`. `fetchInto(ModerationQueueItemDto.class)` мапит по именам колонок рефлексией и в такой ситуации не может однозначно понять, какой `id` куда класть. Поэтому — явный маппинг лямбдой:
```java
dslContext.select(REPORTS.ID, REPORTS.CAR_ID, CARS.VIN, CARS.MAKE, CARS.MODEL, CARS.YEAR,
                REPORTS.INSPECTOR_ID, REPORTS.VERSION_NO, REPORTS.CREATED_AT)
        .from(REPORTS)
        .join(CARS).on(REPORTS.CAR_ID.eq(CARS.ID))
        .where(REPORTS.STATUS.eq("pending_review").and(REPORTS.DELETED_AT.isNull()))
        .orderBy(REPORTS.CREATED_AT.asc())
        .fetch(r -> new ModerationQueueItemDto(
                r.get(REPORTS.ID), r.get(REPORTS.CAR_ID), r.get(CARS.VIN), r.get(CARS.MAKE),
                r.get(CARS.MODEL), r.get(CARS.YEAR), r.get(REPORTS.INSPECTOR_ID),
                r.get(REPORTS.VERSION_NO), r.get(REPORTS.CREATED_AT)));
```
(`fetchInto` без коллизий имён — как в `MeasurementWithPanel` из Блока 7 — по-прежнему нормальный выбор там, где имена не пересекаются; здесь коллизия есть, поэтому явный маппинг.)

### C. Каскад guard-методов по возрастанию строгости (`requireExistingReport` → `requireNotDeleted` → `requirePendingReview`)

Тот же приём, что `requireOwnedReport` → `requireEditableReport` в Блоке 7, только на один уровень длиннее — потому что у модерации на одну причину отказа больше (не только "нет" и "не тот статус", но ещё и "уже удалён"):
```java
private ReportsRecord requireExistingReport(UUID reportId) {
    ReportsRecord report = dsl.selectFrom(REPORTS).where(REPORTS.ID.eq(reportId)).fetchOne();
    if (report == null) throw new AppException(ErrorCode.REPORT_NOT_FOUND);
    return report;
}

private ReportsRecord requireNotDeleted(UUID reportId) {
    ReportsRecord report = requireExistingReport(reportId);
    if (report.getDeletedAt() != null) throw new AppException(ErrorCode.REPORT_ALREADY_DELETED);
    return report;
}

private ReportsRecord requirePendingReview(UUID reportId) {
    ReportsRecord report = requireNotDeleted(reportId);
    if (!"pending_review".equals(report.getStatus())) throw new AppException(ErrorCode.REPORT_NOT_PENDING_REVIEW);
    return report;
}
```
`approve`/`requestRevision` вызывают `requirePendingReview`; `delete` — только `requireNotDeleted` (решение №9); `getReportDetail` — только `requireExistingReport` (решение №4, удалённые видимы для аудита).

---

## Схема — `V008__create_moderation_log_table.sql`

```sql
ALTER TABLE reports ADD COLUMN deleted_at TIMESTAMPTZ;

CREATE TABLE moderation_log (
    id BIGSERIAL PRIMARY KEY,
    report_id UUID NOT NULL REFERENCES reports(id),
    admin_id UUID NOT NULL REFERENCES admins(id),
    action TEXT NOT NULL,
    reason TEXT,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX moderation_log_report_id_idx ON moderation_log (report_id, created_at DESC);
```
`admin_id REFERENCES admins(id)` — таблица `admins` существует с `V002`, так что FK встанет независимо от того, реализован ли уже сервисный код Блока 2 к моменту наката этой миграции.

**Проверка:** `./gradlew flywayMigrate generateJooq` → `Reports.java` получает `DELETED_AT`, появляется `ModerationLog`/`ModerationLogRecord`.

---

## Новые `ErrorCode`

| Код | HTTP | Когда |
|---|---|---|
| `REPORT_NOT_PENDING_REVIEW` | 409 | `approve`/`revise` вызваны на отчёте не в статусе `pending_review` |
| `REPORT_ALREADY_DELETED` | 409 | `delete` вызван повторно на уже удалённом отчёте |

(`REPORT_NOT_FOUND` переиспользуется из Блока 7.)

---

## DTO (`admin/dto/`)

```java
public record ModerationQueueItemDto(UUID reportId, UUID carId, String vin, String make, String model,
                                      Integer year, UUID inspectorId, int versionNo, OffsetDateTime submittedAt) {}

public record ModerationHistoryEntryDto(UUID adminId, String action, String reason, OffsetDateTime createdAt) {}

public record AdminReportDetailDto(ReportDto report, List<ModerationHistoryEntryDto> history) {}

public record ReviseReportRequest(@NotBlank String reasonText) {}
public record DeleteReportRequest(@NotBlank String reasonText) {}
```

---

## `car/service/ReportService.java` — добавить один метод

```java
ReportDto getReportForModeration(UUID reportId);
```
(Плюс правки внутри `ReportServiceImpl`, описанные в решениях №2–4: `buildReportDto` вынесен, `requireOwnedReport` фильтрует `deleted_at`, `requireEditableReport` принимает `draft`/`revision_required`.)

---

## `admin/service/ModerationService.java`

```java
public interface ModerationService {
    List<ModerationQueueItemDto> getQueue();
    AdminReportDetailDto getReportDetail(UUID reportId);
    void approve(UUID reportId, UUID adminId);
    void requestRevision(UUID reportId, UUID adminId, String reasonText);
    void delete(UUID reportId, UUID adminId, String reasonText);
}
```

### `ModerationServiceImpl`

- `getQueue()` — один `SELECT` с `JOIN cars` (см. "Новые технические приёмы", B).
- `getReportDetail(reportId)`:
  1. `requireExistingReport(reportId)` — только проверка существования.
  2. `reportService.getReportForModeration(reportId)`.
  3. `SELECT * FROM moderation_log WHERE report_id=? ORDER BY created_at DESC` → `List<ModerationHistoryEntryDto>`.
- `approve(reportId, adminId)` — `@Transactional`:
  1. `requirePendingReview(reportId)`.
  2. `UPDATE reports SET status='published' WHERE id=?`. *(TODO: версионирование — решение №5.)*
  3. `logDecision(reportId, adminId, "approve", null)`.
  4. Уведомить инспектора: `notify(EMAIL, inspector.email, "Ваш отчёт одобрен и опубликован")`.
  5. Уведомить всех из `report_requests` по `car_id` отчёта (решение №7 — без ссылки).
- `requestRevision(reportId, adminId, reasonText)` — `@Transactional`: `requirePendingReview` → `status='revision_required'` → `logDecision(..., "revise", reasonText)` → уведомить инспектора с текстом причины.
- `delete(reportId, adminId, reasonText)` — `@Transactional`: `requireNotDeleted` → `UPDATE reports SET deleted_at=now()` → `logDecision(..., "delete", reasonText)` → уведомить инспектора.

---

## `admin/controller/ModerationController.java`

```
GET    /admin/reports/queue          getQueue
GET    /admin/reports/{id}           getReportDetail
POST   /admin/reports/{id}/approve   approve
POST   /admin/reports/{id}/revise    requestRevision
DELETE /admin/reports/{id}           delete
```
Каждый — `@AuthenticationPrincipal UUID adminId` (тот же принцип, что `AdminController.me` из Блока 2 — `JwtAuthFilter` кладёт голый `UUID`, отдельного "AdminUser"-объекта нет). Все пути уже под `/admin/**` → `adminChain`/`hasRole("ADMIN")` из Блока 2, никаких правок `SecurityConfig` в этом блоке не требуется.

---

## `notification/NotificationSender.java` — новый метод

```java
void notify(Channel channel, String destination, String message);
```
Реализация — тот же паттерн, что и `send(...)` (лог + `// TODO: интеграция с реальным провайдером`), без `@Async` (объём рассылки при модерации — единицы адресатов за раз, не как OTP на каждый чих). `TestNotificationSender` (тестовый дубль) получает такую же реализацию + `getLastMessage()`/список отправленных сообщений для проверок в тестах.

---

## Тесты

Новый `src/test/java/by/marketplace/admin/ModerationFlowTest.java extends AbstractIntegrationTest`. Фикстуры: инспектор через Telegram (как в `ReportContentFlowTest`), отчёт доведён до `pending_review` (переиспользовать хелперы оттуда — заполнить секции/ЛКП/вывод, залить и подтвердить видео), админ — вставлен напрямую через `DSLContext` (bcrypt-пароль + `totp_secret`), JWT админа получен через `/admin/auth/login` (Блок 2), покупатель с `report_requests`-строкой на тот же `car_id` — через реальный `POST /cars/{carId}/request`.

- `GET /admin/reports/queue` без токена → `401`; с JWT покупателя (роль `BUYER`) → `403`; с JWT админа → `200`, содержит подготовленный отчёт.
- `GET /admin/reports/{id}` → `200`, `history` пуст.
- `POST /admin/reports/{id}/approve` → `200`; в БД `status='published'`; `moderation_log` — одна строка `action='approve'`; `TestNotificationSender` зафиксировал сообщение и инспектору, и покупателю из `report_requests`.
- Повторный `approve` того же отчёта (уже `published`) → `409 REPORT_NOT_PENDING_REVIEW`.
- `POST /admin/reports/{id}/revise` (на свежем pending_review-отчёте) с `reasonText` → `200`, `status='revision_required'`, `moderation_log.reason` сохранён; следом `PUT /inspector/reports/{id}/conclusion` тем же подборщиком → `200` (доказывает, что `requireEditableReport` пропускает `revision_required` — решение №3), затем `POST /inspector/reports/{id}/submit` снова переводит в `pending_review`.
- `DELETE /admin/reports/{id}` → `200`, `deleted_at` проставлен; `GET /inspector/reports/{id}` тем же подборщиком → `404 REPORT_NOT_FOUND` (решение №4); `GET /admin/reports/{id}` → по-прежнему `200` (аудит виден).
- Повторный `DELETE` того же отчёта → `409 REPORT_ALREADY_DELETED`.

---

## Порядок реализации (чтобы компилировалось на каждом шаге)

1. Миграция `V008` → `./gradlew flywayMigrate generateJooq` → `compileJava`.
2. Новые `ErrorCode` + DTO (`admin/dto/*`).
3. `NotificationSender.notify(...)` + реализация + `TestNotificationSender`.
4. Правки в `car/service/ReportService.java`/`ReportServiceImpl` (решения №2–4) — компилировать и прогонять уже существующие тесты Блока 7 (`ReportContentFlowTest`), чтобы убедиться, что расширение `requireEditableReport`/фильтр `deleted_at` не сломало старое поведение.
5. `ModerationService`/`ModerationServiceImpl` — по одному методу (`getQueue` → `getReportDetail` → `approve` → `requestRevision` → `delete`), компилировать после каждого.
6. `ModerationController`.
7. `ModerationFlowTest`.
8. `./gradlew compileJava compileTestJava` после каждого шага; `./gradlew test` — вне sandbox-сессии (Docker недоступен здесь же, как и в предыдущих блоках), и **после** того, как Блок 2 (`PLAN_ADMIN_AUTH.md`) реализован — этот блок зависит от него напрямую (JWT `role=ADMIN`, `adminChain`).
