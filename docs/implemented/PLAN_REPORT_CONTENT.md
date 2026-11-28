# Block 7 — контент отчёта (чеклист, ЛКП, вывод, отправка на модерацию)

## Контекст

Сейчас `ReportService.createReport` (в `car/service/impl/ReportServiceImpl.java`) создаёт только "скелет" отчёта: строку `reports` + 7 пустых строк `report_section` (`summary=""`). Заполнить чеклист, замеры ЛКП, итоговый вывод и отправить отчёт на модерацию — нечем, соответствующих таблиц и методов сервиса нет вообще. Это Блок 7 из `IMPLEMENTATION_PLAN.md` — последний блок перед тем, как можно будет взяться за модерацию (Блок 8) и платежи (Блок 9), которые от него зависят.

Блок реализуем целиком за один заход (решение пользователя): чеклист-пункты + замеры ЛКП + вывод/цена + `submitForModeration` + `getReport`.

## Зафиксированные решения

1. **Гейт видео в `submitForModeration` смягчён.** `VideoProcessingWorker` (ffmpeg) ещё не реализован (отложен в `PLAN_TELEGRAM_INSPECTOR.md`), поэтому `report_media.status` для видео физически никогда не станет `'ready'`. Проверяем `status IN ('pending', 'ready')` — то есть просто "видео загружено", а не "обработано". Явный `// TODO` в коде: ужесточить до `'ready'`, когда появится воркер.
2. **Обязательные фото по типу (одометр/VIN/подборщик/документы) не проверяем.** Для этого понадобился бы отдельный тег `mandatory_type` на `report_media` — это расширение медиа-модели (Блок 6), а не контента отчёта. `submitForModeration` в этом блоке проверяет только: все 7 секций заполнены (summary + хотя бы один пункт чеклиста) и видео загружено. TODO на будущее — зафиксировано в коде, не забыто.
3. **Блокировка редактирования после продажи — через `status='draft'`, не через `purchases`.** Таблицы `purchases` ещё нет (Блок 9). Как только отчёт переходит в `pending_review` (или дальше), статус уже не `draft` — этого достаточно, чтобы `updateSection`/`updatePaintMeasurements`/`updateConclusion` отказывали в правке. Настоящую проверку "уже куплен → нельзя редактировать даже черновик следующей версии" добавит Блок 9 (там появится `version_no`-логика и `purchases`).
4. **`stop_factors` не храним отдельной колонкой**, хотя она есть в ERD `database-schema.md`. Список пунктов со статусом `BAD` — чистая производная от `report_section_item` (`WHERE status='BAD'`), считаем на лету в `getReport`. Та же логика, что и решение "не парсить price/mileage" в `PLAN_AVBY_PARSER.md` — не хранить то, что тривиально вывести запросом, меньше риск рассинхрона.
5. **Замены — replace-all, не point-упдейт.** И `updateSection` (пункты чеклиста секции), и `updatePaintMeasurements` (замеры ЛКП отчёта) — идемпотентные операции "пришёл полный список — заменили всё": `DELETE ... WHERE section_id=?` / `WHERE report_id=?`, затем bulk `INSERT`, в одной `@Transactional`. Проще, чем `ON CONFLICT`-upsert, и корректно обрабатывает случай "пункт убрали из формы" (upsert бы такую строку не удалил).
6. **Уведомление администратора при `submitForModeration` — не делаем.** `NotificationSender.send(channel, destination, code)` спроектирован под OTP (email/SMS с кодом), под "уведомить админа о новом отчёте" не подходит, а `admins`-таблицы (Блок 2) вообще нет. Явный TODO в комментарии, как уже делали для похожих меж-блочных зависимостей.
7. **Цена (`price_byn`, в копейках — см. "Деньги" в `PROJECT_CONTEXT.md`) задаётся вместе с выводом**, в `updateConclusion` — по продуктовому флоу подборщик заполняет итоговый вывод прямо перед отправкой на модерацию, цена логически часть этого шага.
8. **Новый `ReportController`**, а не разрастание `InspectorController` — тот же принцип, что уже применили для `MediaController`: контроллер под `/inspector/**` (уже защищён `inspectorChain` из `SecurityConfig`, доп. правки security не нужны). `POST /inspector/reports` (создание) остаётся в `InspectorController` как есть — трогать не будем.
9. **`GET /reports?carId=...` (список опубликованных отчётов для покупателя) в этот блок не входит** — без модерации (Блок 8) отчёт никогда не станет `status='published'`, эндпоинт сейчас нечего было бы возвращать. Появится вместе с Блоком 8/12.
10. **Ownership-проверка появляется по-настоящему впервые** (раньше было явным TODO): `getReport`/`updateSection`/`updatePaintMeasurements`/`updateConclusion`/`submitForModeration` проверяют `reports.inspector_id == текущий inspectorId` → иначе `403 FORBIDDEN`. Существование отчёта проверяется раньше (`404 REPORT_NOT_FOUND`), чтобы не путать "нет такого отчёта" с "чужой отчёт".

---

## Новые технические приёмы — что это и зачем

Всё, чего раньше не было в проекте и что стоит понять перед тем, как писать код.

### A. Guard-методы `requireOwnedReport` / `requireEditableReport` — зачем два, а не один

`requireOwnedReport` бросает `404 REPORT_NOT_FOUND`, если отчёта нет вообще, и `403 REPORT_ACCESS_DENIED`, если отчёт есть, но принадлежит другому подборщику. Порядок проверок важен: **сначала existence, потом ownership**. Если поменять местами (или слить в одну проверку "не найдено ИЛИ не моё" → всегда 404), для *существующего чужого* отчёта нельзя будет объяснить пользователю, что не так — а с раздельными кодами фронтенд (или вы сами при отладке) сразу видит разницу между "опечатался в id" и "лезешь не в свой отчёт".

`requireEditableReport` — просто обёртка над `requireOwnedReport` с дополнительной проверкой `status == "draft"`. Это ровно та же идея, что уже применялась в `AvByParser`/`InspectorServiceImpl` — маленькие приватные методы, которые кидают `AppException` и переиспользуются несколькими публичными методами сервиса, вместо копипасты проверки в каждом методе.

### B. Replace-all вместо upsert: `DELETE` + bulk `INSERT` в одной транзакции

И для `report_section_item`, и для `paint_measurement` берём подход "клиент прислал полный список — заменяем всё целиком", а не "сравниваем построчно и обновляем разницу" (upsert). Почему:
- Upsert по `(section_id, item_key)` через `ON CONFLICT` (как уже сделано в `InspectorServiceImpl.register` или `CarServiceImpl.findOrCreateByUrl`) отлично работает, когда конфликтующий ключ **не может исчезнуть**. А тут пользователь мог убрать пункт чеклиста из формы — upsert его никогда не удалит, останется "осиротевшая" запись.
- Поэтому проще: `DELETE FROM report_section_item WHERE section_id = ?`, затем вставляем заново то, что реально пришло в запросе.
- Критично, что это **одна `@Transactional`-граница**: если между `DELETE` и `INSERT` что-то упадёт без транзакции — останетесь без данных вообще. `@Transactional` на методе сервиса (как уже стоит на `createReport`) откатывает оба шага разом при любой ошибке.

### C. jOOQ: `LEFT JOIN` + `GROUP BY` + `HAVING` — проверка "все ли секции заполнены" одним запросом

Наивный вариант — в цикле по 7 секциям делать `SELECT COUNT(*) FROM report_section_item WHERE section_id = ?` (7 запросов). Правильнее — один запрос, который сразу вернёт секции-нарушители:

```java
Result<Record2<UUID, Integer>> incomplete = dsl
        .select(REPORT_SECTION.ID, DSL.count(REPORT_SECTION_ITEM.ID))
        .from(REPORT_SECTION)
        .leftJoin(REPORT_SECTION_ITEM).on(REPORT_SECTION_ITEM.SECTION_ID.eq(REPORT_SECTION.ID))
        .where(REPORT_SECTION.REPORT_ID.eq(reportId))
        .groupBy(REPORT_SECTION.ID, REPORT_SECTION.SUMMARY)
        .having(DSL.count(REPORT_SECTION_ITEM.ID).eq(0).or(REPORT_SECTION.SUMMARY.eq("")))
        .fetch();

if (!incomplete.isEmpty()) {
    throw new AppException(ErrorCode.REPORT_INCOMPLETE);
}
```
- `leftJoin` — **обязательно** left, не inner: секция без единого пункта чеклиста (пустой `report_section_item`) всё равно должна попасть в результат, чтобы её можно было отбраковать. Inner join такую секцию просто не покажет — и проверка молча пропустит незаполненную секцию.
- `groupBy` — схлопывает N строк (секция × её пункты) в одну строку на секцию, чтобы посчитать `count`.
- `having` — это `WHERE`, который применяется **после** `GROUP BY` (к агрегату). Обычный `where` тут использовать нельзя — на момент его выполнения `count(...)` ещё не посчитан.
- Если `incomplete` не пуст — значит нашлась хотя бы одна секция без пунктов или с пустым summary → `REPORT_INCOMPLETE`.

### D. Сборка `ReportDto` в Java, а не одним jOOQ-запросом

В проекте нигде ещё нет вложенных jOOQ-запросов (`multiset`/`fetchGroups`) — стиль везде "простой плоский `SELECT`, дальше руками в Java". Для `getReport` держим тот же стиль:
1. Плоско тянем `report_section`, `report_section_item`, `report_media`, `paint_measurement` — 4 отдельных `SELECT`.
2. В Java группируем: `Map<UUID, List<ReportSectionItemRecord>> itemsBySectionId = items.stream().collect(Collectors.groupingBy(ReportSectionItemRecord::getSectionId))`.
3. Собираем `ReportSectionDto` для каждой `report_section`, подставляя `itemsBySectionId.getOrDefault(section.getId(), List.of())`.

Это чуть больше кода, чем один "умный" запрос, но каждый шаг тривиально читается и отлаживается — то же обоснование, каким в проекте уже объяснили отказ от repository-слоя (простота важнее сокращения строк).

### E. `@Valid` на списке (`@Valid List<SectionItemInput>`)

Раньше во всех DTO поля были плоские (`String`, `UUID`, `Long`) — Bean Validation просто проверяла их напрямую. Как только внутри DTO появляется список **других** DTO с собственными `@NotBlank`/`@NotNull`, аннотации на элементах списка **не сработают сами по себе** — Spring провалидирует только верхний уровень (`items != null`), но не заглянет внутрь каждого `SectionItemInput`. Явный `@Valid` перед `List<...>` — команда "провалидируй и каждый элемент тоже". Без него, например, `SectionItemInput(itemKey=null, ...)` внутри списка проскочит мимо `@NotBlank` и упадёт только на NPE где-то в сервисе, а не на аккуратной 400-ошибке.

### F. Seed-данные прямо в Flyway-миграции

`INSERT INTO paint_panel (...) VALUES (...)` в той же миграции, что и `CREATE TABLE` — обычный SQL, ничего нового по механике (`flywayMigrate` прогоняет файл целиком построчно). Отличие от предыдущих миграций только в том, что раньше миграции создавали только структуру, а тут ещё и наполняют справочник данными — это нормально для таблиц-справочников, которые не меняются рантаймом (ни management-скрипта, ни админки для них не будет).

---

## Схема — `V007__create_report_content_tables.sql`

Именование в единственном числе — как уже сделано для `report_section` (не `report_sections`, как в первоначальном плане), чтобы не плодить непоследовательность.

```sql
ALTER TABLE reports ADD COLUMN price_byn BIGINT;
ALTER TABLE reports ADD COLUMN conclusion_text TEXT;

CREATE TABLE report_section_item (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    section_id UUID NOT NULL REFERENCES report_section(id),
    item_key TEXT NOT NULL,
    status TEXT NOT NULL,
    comment TEXT,
    order_no INT NOT NULL DEFAULT 0
);
CREATE UNIQUE INDEX report_section_item_section_key_idx ON report_section_item (section_id, item_key);

CREATE TABLE paint_panel (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    code TEXT NOT NULL UNIQUE,
    name_ru TEXT NOT NULL,
    order_no INT NOT NULL
);

INSERT INTO paint_panel (code, name_ru, order_no) VALUES
    ('HOOD', 'Капот', 1),
    ('ROOF', 'Крыша', 2),
    ('TRUNK', 'Крышка багажника', 3),
    ('FRONT_BUMPER', 'Передний бампер', 4),
    ('REAR_BUMPER', 'Задний бампер', 5),
    ('FENDER_FL', 'Переднее левое крыло', 6),
    ('FENDER_FR', 'Переднее правое крыло', 7),
    ('FENDER_RL', 'Заднее левое крыло', 8),
    ('FENDER_RR', 'Заднее правое крыло', 9),
    ('DOOR_FL', 'Передняя левая дверь', 10),
    ('DOOR_FR', 'Передняя правая дверь', 11),
    ('DOOR_RL', 'Задняя левая дверь', 12),
    ('DOOR_RR', 'Задняя правая дверь', 13),
    ('SILL_L', 'Левый порог', 14),
    ('SILL_R', 'Правый порог', 15);

CREATE TABLE paint_measurement (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    report_id UUID NOT NULL REFERENCES reports(id),
    panel_id UUID NOT NULL REFERENCES paint_panel(id),
    spot TEXT,
    thickness_um INT NOT NULL,
    note TEXT
);
```

`paint_panel` — справочник, сидируется прямо в миграции (как советует `database-schema.md`: "seeded через Flyway, не редактируется").

**Проверка:** `./gradlew flywayMigrate generateJooq` → в `build/generated-sources/jooq/.../tables/` появляются `ReportSectionItem`, `PaintPanel`, `PaintMeasurement`; в `Reports.java` — новые поля `PRICE_BYN`, `CONCLUSION_TEXT`.

---

## Новые `ErrorCode` (в `shared/exception/ErrorCode.java`)

| Код | HTTP | Когда |
|---|---|---|
| `REPORT_NOT_FOUND` | 404 | `reportId` не существует |
| `SECTION_NOT_FOUND` | 404 | `sectionId` не существует или не принадлежит `reportId` |
| `PANEL_NOT_FOUND` | 404 | `panelId` в замерах ЛКП не найден в `paint_panel` |
| `REPORT_ACCESS_DENIED` | 403 | `reports.inspector_id` не совпадает с вызывающим подборщиком |
| `REPORT_NOT_EDITABLE` | 409 | попытка править/повторно отправить отчёт не в статусе `draft` |
| `REPORT_INCOMPLETE` | 409 | `submitForModeration` — не все секции заполнены / нет видео |

---

## `car/enums/ItemStatus.java`

```java
public enum ItemStatus { OK, WARN, BAD }
```
Хранится в `report_section_item.status` как `.name()` — тот же приём, что уже используется для `SectionKey`/`MediaKind`.

---

## DTO (пакет `car/dto`, рядом с `CarDto`/`CarParseData`)

```java
public record SectionItemInput(@NotBlank String itemKey, @NotNull ItemStatus status, String comment) {}
public record UpdateSectionRequest(@NotBlank String summary, @NotNull @Valid List<SectionItemInput> items) {}

public record PaintMeasurementInput(@NotNull UUID panelId, String spot, @NotNull Integer thicknessUm, String note) {}
public record UpdatePaintMeasurementsRequest(@NotNull @Valid List<PaintMeasurementInput> measurements) {}

public record UpdateConclusionRequest(@NotBlank String conclusionText, @NotNull Long priceByn) {}

public record SectionItemDto(String itemKey, ItemStatus status, String comment) {}
public record ReportMediaDto(UUID id, String kind, String s3Key, String status, int orderNo) {}
public record ReportSectionDto(UUID id, String sectionKey, int orderNo, String summary,
                                List<SectionItemDto> items, List<ReportMediaDto> media) {}
public record PaintMeasurementDto(UUID id, String panelCode, String panelNameRu, String spot,
                                   int thicknessUm, String note) {}
public record ReportDto(UUID id, UUID carId, UUID inspectorId, int versionNo, String status,
                         Long priceByn, String conclusionText, List<String> stopFactors,
                         List<ReportSectionDto> sections, List<PaintMeasurementDto> paintMeasurements,
                         List<ReportMediaDto> globalMedia) {}
```
`globalMedia` — строки `report_media` с `section_id IS NULL` (видео) — та же nullable-конвенция, что уже реализована в `MediaServiceImpl.buildS3key`.

---

## `car/service/ReportService.java` — расширить интерфейс

```java
UUID createReport(UUID inspectorId, UUID carId); // без изменений

void updateSection(UUID reportId, UUID sectionId, UUID inspectorId, UpdateSectionRequest req);
void updatePaintMeasurements(UUID reportId, UUID inspectorId, UpdatePaintMeasurementsRequest req);
void updateConclusion(UUID reportId, UUID inspectorId, UpdateConclusionRequest req);
ReportDto getReport(UUID reportId, UUID inspectorId);
void submitForModeration(UUID reportId, UUID inspectorId);
```

### `ReportServiceImpl` — общая приватная проверка

```java
private ReportsRecord requireOwnedReport(UUID reportId, UUID inspectorId) {
    ReportsRecord report = dsl.selectFrom(REPORTS).where(REPORTS.ID.eq(reportId)).fetchOne();
    if (report == null) throw new AppException(ErrorCode.REPORT_NOT_FOUND);
    if (!report.getInspectorId().equals(inspectorId)) throw new AppException(ErrorCode.REPORT_ACCESS_DENIED);
    return report;
}

private ReportsRecord requireEditableReport(UUID reportId, UUID inspectorId) {
    ReportsRecord report = requireOwnedReport(reportId, inspectorId);
    if (!"draft".equals(report.getStatus())) throw new AppException(ErrorCode.REPORT_NOT_EDITABLE);
    return report;
}
```
`getReport` вызывает только `requireOwnedReport` (читать можно и не-черновик); остальные четыре метода — `requireEditableReport`.

### `updateSection`

1. `requireEditableReport(reportId, inspectorId)`.
2. Проверить, что `sectionId` принадлежит `reportId` (`SELECT ... WHERE id=? AND report_id=?` → иначе `SECTION_NOT_FOUND`).
3. `@Transactional`: `UPDATE report_section SET summary=? WHERE id=?`; `DELETE FROM report_section_item WHERE section_id=?`; bulk `INSERT` новых `items` (аналог `InsertValuesStep4` из `ReportServiceImpl.createReport` — тот же паттерн цикла `.values(...)`).

### `updatePaintMeasurements`

1. `requireEditableReport`.
2. Проверить, что все `panelId` существуют в `paint_panel` (один `SELECT ... WHERE id IN (...)`, сравнить размер с запросом → иначе `PANEL_NOT_FOUND`) — чтобы не ловить сырую ошибку FK-constraint.
3. `@Transactional`: `DELETE FROM paint_measurement WHERE report_id=?`, bulk `INSERT`.

### `updateConclusion`

`requireEditableReport` → `UPDATE reports SET conclusion_text=?, price_byn=? WHERE id=?`.

### `getReport`

`requireOwnedReport`, затем набор `SELECT`-ов (без repository-слоя, как решено для всего проекта):
- `report_section WHERE report_id=? ORDER BY order_no`
- `report_section_item WHERE section_id IN (...)` — сгруппировать в Java по `section_id`
- `report_media WHERE report_id=?` — разложить на "по секциям" (`section_id` совпадает) и `globalMedia` (`section_id IS NULL`)
- `paint_measurement JOIN paint_panel ON panel_id=paint_panel.id WHERE report_id=?`
- `stopFactors` — из уже полученных `report_section_item`, фильтр `status == BAD`, `map(item -> item.itemKey())`, без отдельного запроса.

Собрать `ReportDto` в Java (не через jOOQ multiset — в проекте нигде ещё не используются вложенные jOOQ-запросы, отдельный `Map<UUID, List<...>>` группировкой проще и последовательнее со стилем `CarServiceImpl`/`InspectorServiceImpl`).

### `submitForModeration`

1. `requireEditableReport`.
2. Все 7 `report_section` строк отчёта: `summary` не пустой И есть хотя бы одна `report_section_item` — один `SELECT` с `LEFT JOIN` + `GROUP BY`, посчитать секции, которые не проходят условие; если такие есть → `REPORT_INCOMPLETE`.
3. Есть `report_media WHERE report_id=? AND section_id IS NULL AND kind='VIDEO' AND status IN ('pending','ready')` → иначе `REPORT_INCOMPLETE`. *(TODO: ужесточить до `status='ready'`, когда появится `VideoProcessingWorker`.)*
4. `conclusion_text`/`price_byn` заполнены (не `null`/blank) → иначе `REPORT_INCOMPLETE`.
5. `UPDATE reports SET status='pending_review'`. *(TODO: уведомить администратора — появится вместе с Блоком 2/4.)*

---

## `inspector/controller/ReportController.java` (новый файл, рядом с `MediaController`)

```
PUT  /inspector/reports/{reportId}/sections/{sectionId}   updateSection
PUT  /inspector/reports/{reportId}/paint                  updatePaintMeasurements
PUT  /inspector/reports/{reportId}/conclusion             updateConclusion
POST /inspector/reports/{reportId}/submit                 submitForModeration
GET  /inspector/reports/{reportId}                        getReport
```
Каждый метод — тот же паттерн, что уже в `InspectorController.reports(...)`: `@AuthenticationPrincipal TelegramUser` → `inspectorService.findByTelegramId(user.id())` → `.id()` передаётся в `ReportService`. Security ничего менять не нужно — все пути уже под `/inspector/**`.

---

## Тесты

Новый `src/test/java/by/marketplace/inspector/ReportContentFlowTest.java extends AbstractIntegrationTest` — по образцу `InspectorReportFlowTest`/`MediaFlowTest` (тот же `@BeforeEach`: замокать `AvByParser`, создать inspector, создать report через реальный `POST /inspector/reports`). Кейсы:

- `updateSection` → 200, в БД правильные `report_section.summary` + набор `report_section_item`; повторный вызов с другим набором items — старые пункты действительно исчезли (проверка replace-all).
- `updateSection` на чужом отчёте (другой `telegramUserId`/inspector) → 403 `REPORT_ACCESS_DENIED`.
- `updateSection` несуществующим `sectionId` → 404 `SECTION_NOT_FOUND`.
- `updatePaintMeasurements` → 200, замеры сохранены с правильным `panelCode`; несуществующий `panelId` → 404 `PANEL_NOT_FOUND`.
- `updateConclusion` → 200, `price_byn`/`conclusion_text` обновлены.
- `getReport` → полный граф: секции + items + медиа + замеры + `stopFactors` содержит только `item_key` со статусом `BAD`.
- `submitForModeration`: без заполненных секций → 409 `REPORT_INCOMPLETE`; после заполнения всех 7 секций + загрузки видео (переиспользовать presigned-url/confirm flow из `MediaFlowTest`) + `updateConclusion` → 200, `reports.status == 'pending_review'`.
- `submitForModeration` дважды подряд → второй раз 409 `REPORT_NOT_EDITABLE` (уже не `draft`).

---

## Порядок реализации (чтобы компилировалось на каждом шаге)

1. Миграция `V007` → `./gradlew flywayMigrate generateJooq` → `compileJava` (новых классов ещё нет, но схема должна накатиться).
2. `ItemStatus` + новые `ErrorCode` + DTO.
3. `ReportService`/`ReportServiceImpl` — по одному методу, компилировать после каждого.
4. `ReportController`.
5. `ReportContentFlowTest`.
6. `./gradlew compileJava compileTestJava` — обязательно после каждого шага (правило проекта).
7. `./gradlew test` — здесь важное ограничение: в этой sandbox-сессии Testcontainers не может поднять Docker (`docker.sock` закрыт политикой), поэтому `AbstractIntegrationTest`-наследники здесь всегда падают с `Could not find a valid Docker environment` — это не баг кода. Гонять `ReportContentFlowTest` нужно будет в обычном (не sandboxed) окружении.
