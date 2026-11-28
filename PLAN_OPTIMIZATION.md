# Оптимизация и рефакторинг — устранение дублирования (тесты + основной код)

## Контекст

Блоки 1–11 реализованы, Блок 12 (`PLAN_REPORT_VIEW.md`) в работе: в рабочем дереве есть незакоммиченные `purchase/dto/ReportViewDto*.java`, `config/AppProperties.java`, правка `ErrorCode.java` (`ACCESS_TOKEN_INVALID`). **Этот план ничего не меняет в поведении API.** Он о том, чтобы:

1. убрать из тестов копипасту (одни и те же фикстуры переписаны в 5–11 файлах);
2. сократить число Spring-контекстов в тестовом прогоне (сейчас их 3 вместо 1);
3. убрать дублирование в `src/main` (хэширование токенов, строки статусов, проверки `requireXxx`);
4. добавить недостающие индексы и поправить транзакционные границы;
5. попутно зафиксировать баги, которые всплыли при сравнении дублей (они выделены отдельно, их исправлять отдельными коммитами, тест пишется первым).

**Как работать с планом.** Каждый шаг в разделе «Порядок реализации» — отдельный коммит, после которого всё компилируется и тесты зелёные. Сниппеты ниже — «было → станет» и сигнатуры, а не готовая реализация: тело методов пишешь сам.

**Проверка в песочнице.** Testcontainers внутри sandbox может не подняться (Docker socket закрыт, нужен Colima-профиль), поэтому минимальная проверка на каждом шаге:
```bash
./gradlew compileJava compileTestJava
```
Полный `./gradlew test` запускай там, где есть Docker. Перед началом работы закоммить Блок 12 (или веди оптимизацию в отдельной ветке), иначе шаги B2/B4 будут конфликтовать с `ReportAccessServiceImpl`.

---

## Гочи, найденные при разборе текущего кода

1. **В тестах сейчас поднимается 3 разных Spring-контекста, а не один.** Ключ кеша контекстов Spring включает набор `@MockitoBean`. Сейчас получается так:
   - **контекст A, без моков:** `PayoutFlowTest`, `PayoutBatchFlowTest`, `PayoutBatchAdminFlowTest`, `AdminInspectorFlowTest`, `InspectorFlowTest`, `AdminAuthFlowTest`, `OtpRateLimitTest`, `AuthFlowTest`;
   - **контекст B, `@MockitoBean BePaidClient`:** `PurchaseFlowTest:43-44`, `ReconcileFlowTest:30-31`;
   - **контекст C, `@MockitoBean AvByParser`:** `ModerationFlowTest:77-78`, `ReportContentFlowTest:38-39`, `MediaFlowTest:40-41`, `InspectorReportFlowTest:37-38`.

   `AuthControllerTest` — это `@WebMvcTest`-срез, у него контекст свой по определению, это нормально. Каждый лишний контекст — это повторный старт Tomcat на случайном порту, Hikari-пул на 10 соединений к тому же Postgres и проход Flyway. Внутри B и C кеш работает, потому что поле называется одинаково (`bePaidClient` / `avByParser`): при поиске мока по типу имя поля и его аннотации входят в ключ кеша. Решение — шаг A1: оба мока переезжают в `AbstractIntegrationTest`. Проверить можно так: добавь в тестовый конфиг `logging.level.org.springframework.test.context.cache=DEBUG`, и Spring в конце прогона напечатает `size = N` для кеша контекстов.

2. **Singleton-контейнеры уже сделаны правильно, но с мелочами.** `AbstractIntegrationTest:50-64` стартует Postgres и MinIO в `static {}`: один раз на JVM, Ryuk убирает их после прогона. Это корректный singleton-паттерн. Что можно поправить:
   - `@Testcontainers` (`:19`) ничего не делает: полей с `@Container` нет. Аннотацию стоит убрать, чтобы не путала.
   - `minio/minio:latest` (`:46`) — плавающий тег, прогон невоспроизводим. Зафиксируй конкретную версию.
   - `withReuse(true)` — **опционально и с подвохом.** Флаг работает только при `testcontainers.reuse.enable=true` в `~/.testcontainers.properties` (файл лежит в `$HOME`, в песочнице туда не пишется). Кроме того, при переиспользовании контейнера бакет уже существует, и `makeBucket` (`:60`) упадёт. Понадобится проверка `bucketExists`. Пока не трогай.

3. **`AdminAuthFlowTest:46` — `dsl.truncate("admins").execute()` без `CASCADE`.** По семантике PostgreSQL `TRUNCATE` таблицы, на которую ссылается FK (`moderation_log.admin_id REFERENCES admins`, `V008__create_moderation_log_table.sql:6`), падает с `cannot truncate a table referenced in a foreign key constraint`, даже если `moderation_log` пуста. Скорее всего, тест красный с момента появления V008. Проверь прогоном. Общая очистка из шага A1 закрывает вопрос в любом случае.

4. **`paint_panel` нельзя чистить.** Эту таблицу наполняет сама миграция (`V007__create_report_content_tables.sql:19-34`), а тесты опираются на панель `HOOD` (`ReportContentFlowTest:275, 381`). Общий `TRUNCATE` должен исключать `PAINT_PANEL`. `flyway_schema_history` и так исключена из jOOQ-кодогенерации (`build.gradle`, `excludes = 'flyway_schema_history'`).

5. **`TestNotificationSender` — общее состояние, которое чистится непоследовательно.** Где-то `clearMessages()` (`ReconcileFlowTest:56`, `PayoutBatchFlowTest:41`, `PayoutBatchAdminFlowTest:62`), где-то `getMessages().clear()` (`ModerationFlowTest:117`, `AdminInspectorFlowTest:79`), а `PurchaseFlowTest` не чистит вообще. При этом он проверяет `assertThat(testNotificationSender.getMessages()).isNotEmpty()` (`PurchaseFlowTest:170`). Он делит контекст B с `ReconcileFlowTest`, который сам шлёт уведомления, так что эта проверка может пройти на чужих сообщениях (ложноположительный тест). `lastCode` не сбрасывается никогда.

6. **`insertPurchase` в двух файлах принимает аргументы в разном порядке.** `PurchaseFlowTest:506` — `(reportId, buyerId, ...)`, `ReconcileFlowTest:232` — `(buyerId, reportId, ...)`. Оба аргумента `UUID`, компилятор перепутанный порядок не поймает. Это главный довод за общую фикстуру с именованными параметрами (builder / `Consumer<Record>`).

7. **Для тестов, которые не проверяют аутентификацию, JWT админа можно генерировать напрямую, но `adminId` должен быть настоящим.** `moderation_log.admin_id NOT NULL REFERENCES admins(id)` (`V008:6`): approve/revise/delete со случайным UUID в токене упадут на FK. Поэтому хелпер — «вставить админа → выдать токен на его id», а не `UUID.randomUUID()`.

8. **`@Scheduled` в проде не срабатывает вообще.** `@EnableScheduling` нет ни в `Application.java`, ни в `config/*` (grep по проекту пустой). Поэтому `PayoutBatchScheduler.createMonthlyBatches` (`:26`) и `BePaidReconcileService.reconcile` (`:32`) вызываются только из тестов. Когда включишь (шаг B6), учти, что в тестах крон каждые 15 минут может выстрелить посреди прогона. Включай через свойство, в тестах выключенное.

9. **`sha256` в `PurchaseServiceImpl:35` — это `org.apache.commons.codec`, которого нет в `build.gradle`.** Он приезжает транзитивно. Если транзитивная зависимость пропадёт, main перестанет компилироваться. Шаг B2 это устраняет.

10. **Переименования, которые меняют JSON/API-контракт, не бесплатны.** `NOT_ALLOWDED_MEDIA_TYPE` — это значение `errorCode`, которое видит фронт (`GlobalExceptionHandler:39`). Поле `ConfirmUploadRequest.s3key` (при `PresignedUrlResponse.s3Key`) — это имя JSON-поля в запросе. Имена Java-классов и методов (`ModerationHistroyEntryDto`, `generatePresignateUrl`, `cardId`) переименовываются свободно.

---

## Зафиксированные решения

1. **Правило «явно vs DRY» в тестах (DAMP > DRY):**
   - **Прячем в хелперы** всё, что для сценария — шум: марку машины, телефон, email подборщика, очистку БД, сборку заголовков аутентификации, многошаговые предусловия («довести отчёт до `pending_review`»).
   - **Оставляем в тесте** то, что тест проверяет: сам запрос под тестом, значения, от которых зависит ассерт, и сам ассерт. Пример: `PurchaseFlowTest:162` проверяет выплату `80000L`, которая выводится из цены `100000` в `insertPurchase`. Если цена спрячется в дефолт фикстуры, читатель не увидит, откуда 80000. В таких тестах цену передаём явно: `purchase(p -> p.setAmountByn(100_000L))`.
   - **Правило трёх:** выносим в общий хелпер, когда копий 3 и больше в разных файлах. Две копии в одном файле — приватный метод этого же файла.
   - **Хелпер называем по смыслу домена** (`createPendingReviewReport`, `postBePaidWebhook`), а не по технике (`doPost`). Обёртку «переименовать `restTemplate.exchange` в `post()`» не делаем: она ничего не добавляет. Хороший образец уже есть: `ReportContentFlowTest.putSection/putConclusion/submitReport` (`:86-131`).
   - **Хелперы предусловий сами проверяют свой успех** (`assertThat(...).isEqualTo(OK)` внутри, как сейчас в `uploadAndConfirmMedia`). Тогда тест падает на понятном шаге, а не через три строки с NPE.
   - **Никакой логики (`if`/циклов) в тестах**, если только она не и есть сценарий.

2. **Один Spring-контекст на все интеграционные тесты.** Моки `BePaidClient` и `AvByParser` объявляются в `AbstractIntegrationTest` с дефолтными стабами. Тест, которому нужно другое поведение, переопределяет стаб у себя, как `PurchaseFlowTest:446` уже делает. Контексту A моки не мешают: ни один его тест не ходит в bePaid. `AdminInspectorFlowTest.bannedInspector_cannotCreateReport` падает на проверке бана (`InspectorController:48`) раньше вызова парсера (`:52`).

3. **Очистка БД одним `TRUNCATE ... CASCADE` по всем таблицам схемы, кроме `PAINT_PANEL`.** Список берём из сгенерированного `Public.PUBLIC.getTables()`, а не пишем руками: новая таблица из будущей миграции подхватится автоматически. У jOOQ 3.20.8 есть перегрузка `truncate(Collection<? extends Table<?>>)`, проверено по `DSLContext.class`.

4. **Фикстуры БД — обычный класс `TestFixtures(DSLContext)`, не Spring-бин.** Создаётся в базовом классе. Стиль — дефолты плюс `Consumer<XxxRecord>` для переопределения полей. Сгенерированные records — `UpdatableRecordImpl` (проверено по `build/generated-sources/.../InspectorsRecord.java:20`), так что `dsl.newRecord(TABLE)` → настроить → `store()` работает, а `id` из `DEFAULT gen_random_uuid()` подтягивается обратно в запись.

5. **Хэширование токенов — один утилитный класс `shared/security/TokenHasher`** (`randomToken()` + `sha256Hex(String)`). Формат — lowercase hex от SHA-256 по UTF-8, **в точности как сейчас** в `JwtServiceImpl:139-147` и `PurchaseServiceImpl:263`. Иначе все уже выданные refresh-токены в БД перестанут находиться.

6. **Строковые статусы переводим в enum по образцу существующего `ReportStatus`** (`code` + `getCode()`). Значения в БД не меняются, миграция не нужна.

7. **Индексы — новой миграцией `V010__add_indexes.sql`.** Старые миграции не редактируем: Flyway проверяет checksum.

8. **Баги, найденные попутно, не смешиваем с рефакторингом.** Каждый чиним отдельным коммитом, сначала падающий тест, потом фикс. Список — в разделе «Баги и пробелы».

---

## Часть A. Тесты

### A-1. Инвентаризация дублирования (с количеством копий)

| # | Что дублируется | Где (файл:строки) | Копий |
|---|---|---|---|
| 1 | Вставка подборщика (`INSPECTORS`: `USER_ID`, `FIRST_NAME`, `"375291234567"`, `"test@test.com"`) | `PurchaseFlowTest:471-479`, `ReconcileFlowTest:198-206`, `PayoutFlowTest:76-84`, `PayoutBatchAdminFlowTest:243-251`, `PayoutBatchFlowTest:74-82`, `ModerationFlowTest:104-109`, `AdminInspectorFlowTest:65-71, 84-90`, `ReportContentFlowTest:61-67, 243-248`, `MediaFlowTest:62-68`, `InspectorReportFlowTest:87-93`, `InspectorFlowTest:116-122, 151-157` | **14 в 11 файлах** |
| 2 | Машина + отчёт (`CARS` Tesla Model S 2022 → `REPORTS`) | `PurchaseFlowTest:481-497`, `ReconcileFlowTest:208-223`, `PayoutBatchAdminFlowTest:254-267`, `PayoutBatchFlowTest:85-98` | 4 |
| 3 | Покупатель (`USERS.EMAIL`) | `PurchaseFlowTest:499-504`, `ReconcileFlowTest:225-230`, `PayoutBatchAdminFlowTest:269-272`, `PayoutBatchFlowTest:100-103`, `ModerationFlowTest:304-307` | 5 |
| 4 | Покупка (`PURCHASES`), **с разным порядком аргументов** (гоча 6) | `PurchaseFlowTest:506-515`, `ReconcileFlowTest:232-242`, `PayoutBatchAdminFlowTest:274-280`, `PayoutBatchFlowTest:105-111` | 4 |
| 5 | `insertPayout` целиком (car → report → buyer → purchase → payout), 36 одинаковых строк | `PayoutBatchAdminFlowTest:253-288` ≡ `PayoutBatchFlowTest:84-119` | 2 (идентичны) |
| 6 | `PAYOUT_BATCHES` вставка | `PayoutFlowTest:86-95`, `PayoutBatchAdminFlowTest:151-158` | 2 |
| 7 | Константы админа `ADMIN_EMAIL/PASSWORD/TOTP_SECRET` + вставка в `ADMINS` с `passwordEncoder.encode` | константы: `PayoutBatchAdminFlowTest:29-31`, `ModerationFlowTest:67-69`, `AdminInspectorFlowTest:32-34`; вставка: `PayoutBatchAdminFlowTest:64-68`, `ModerationFlowTest:111-115`, `AdminInspectorFlowTest:73-77`, `AdminAuthFlowTest:48-51, 72-76, 92-95, 117-120, 143-147, 171-175, 225-229` | 3 + **10 вставок** |
| 8 | Генерация TOTP-кода | `AdminTestUtils:30-31`, `AdminAuthFlowTest:178-179, 231-232` | 3 |
| 9 | Логин админа → Bearer (дубль `AdminTestUtils.adminHeaders`) | `AdminAuthFlowTest:231-243`; обёртки `adminHeaders()`: `ModerationFlowTest:125-127`, `AdminInspectorFlowTest:238-240` | 3 |
| 10 | `buyerHeaders()` через `jwtService.generateAccessToken(..., "BUYER")` | `PurchaseFlowTest:517-521`, `PayoutBatchAdminFlowTest:229-235`, `ModerationFlowTest:130-136`, `AdminInspectorFlowTest:242-248`, `AdminAuthFlowTest:204-208` | 5 |
| 11 | `X-Telegram-Data` заголовок из `buildValidInitData(...)` | методы: `ModerationFlowTest:194-200`, `AdminInspectorFlowTest:250-256`; inline: `ReportContentFlowTest:55-57, 250-252`, `MediaFlowTest:56-58`, `InspectorReportFlowTest:58-61, 80-83`, `InspectorFlowTest:54-57, 76-79, 109-112, 142-147` | **11** |
| 12 | Стаб `avByParser.parse(...)` → `CarParseData("12345678901234567","Toyota","Camry",2020)` | `ModerationFlowTest:94-95`, `ReportContentFlowTest:50`, `MediaFlowTest:51`, `InspectorReportFlowTest:43` | 4 |
| 13 | Создание отчёта через `POST /inspector/reports` (+ av.by URL-литерал) | `ModerationFlowTest:142-150`, `ReportContentFlowTest:69-80`, `MediaFlowTest:70-81`, `InspectorReportFlowTest:63-72, 95-104`, `AdminInspectorFlowTest:217-223` | 6 |
| 14 | `setUp` целиком (стаб парсера + truncate + заголовок + подборщик + отчёт + секция) | `ReportContentFlowTest:48-84` ≈ `MediaFlowTest:49-99` | 2 (почти идентичны) |
| 15 | Загрузка медиа: presign → PUT в MinIO → confirm | `ModerationFlowTest:202-231`, `ReportContentFlowTest:133-177` (уже обобщён!), `MediaFlowTest:102-153, 189-242` (inline в тестах) | 4 |
| 16 | «Заполнить все секции» (цикл по `REPORT_SECTION.ID` + PUT) | `ModerationFlowTest:152-170`, `ReportContentFlowTest:325-339` | 2 |
| 17 | Вебхук bePaid: `Authorization: Basic dGVzdDp0ZXN0` | `PurchaseFlowTest:132, 182, 299, 333` (+ неверный `:266`) | 4 |
| 18 | Вебхук bePaid: JSON-тело строкой | `PurchaseFlowTest:134-139, 184-189, 268-272, 301-305, 336-340, 356-360, 386-390` | **7** |
| 19 | Вебхук bePaid: `exchange("/webhooks/bepaid", POST, ...)` | `PurchaseFlowTest:141-146, 191-196, 207-212, 274-279, 307-312, 342-347, 362-367, 392-397` | **8** |
| 20 | «Прочитать покупку по id» `dsl.selectFrom(PURCHASES).where(ID.eq(..)).fetchOne()` | `PurchaseFlowTest:150, 200, 285, 316, 370, 401`, `ReconcileFlowTest:72, 109, 142, 166` | 10 |
| 21 | Пара ассертов «ни выплаты, ни токена» (`fetchCount` payouts = 0 и tokens = 0) | `PurchaseFlowTest:321-327, 406-412`, `ReconcileFlowTest:115-127, 172-184` | 4 |
| 22 | `response.getBody().getProperties().get("errorCode")` | `PurchaseFlowTest:98, 282, 437, 458`; `ModerationFlowTest:362, 451, 476`; `ReportContentFlowTest:259, 270, 295, 320, 368`; `MediaFlowTest:184`; `InspectorReportFlowTest:74`; `AdminAuthFlowTest:66, 86, 105, 157` | **18 inline** |
| 23 | Приватный `assertErrorCode(...)`, две одинаковые копии | `PayoutBatchAdminFlowTest:237-241` ≡ `AdminInspectorFlowTest:270-274` | 2 |
| 24 | Ассерт `AppException` с кодом, три разных стиля: `assertThatThrownBy` / `catchThrowableOfType` / `assertThrows` | `PayoutFlowTest:61-63, 71-73`; `TelegramInitDataValidatorTest:52-54, 63-65`; `AvByParserTest:139-141, 148-150`; `OtpRateLimitTest:71-75` | 7 |
| 25 | `@BeforeEach` с собственным списком truncate | `PurchaseFlowTest:70-80`, `ReconcileFlowTest:46-54`, `PayoutFlowTest:34-39`, `PayoutBatchFlowTest:33-39`, `PayoutBatchAdminFlowTest:53-60`, `ModerationFlowTest:97-102`, `AdminInspectorFlowTest:58-63`, `ReportContentFlowTest:52-53`, `MediaFlowTest:53-54`, `InspectorReportFlowTest:45-46`, `InspectorFlowTest:38`, `AdminAuthFlowTest:46`, `OtpRateLimitTest:37`, `AuthFlowTest:34` | **14 вариантов** |
| 26 | `@Autowired`-конструктор, переприсваивающий `restTemplate`/`dsl`/`notificationSender` | во всех 14 интеграционных классах | 14 |
| 27 | `"test-token"` бота Telegram | `AbstractIntegrationTest:21`, `application-test.yml:9`, `InspectorUtils:19`, `TelegramInitDataValidatorTest:24` | 4 |
| 28 | `USER_ID/FIRST_NAME/USERNAME` | `InspectorUtils:11-14` ≡ `TelegramInitDataValidatorTest:20-22` | 2 |
| 29 | Сборка одностолбцового `MockResult` для jOOQ `MockDataProvider` | `CarServiceTest:42-47, 78-83`, `JwtServiceTest:91-96` | 3 (мелочь) |

**Buyer JWT через OTP** (`/auth/otp/send` + `/verify`) встречается только в `AuthFlowTest` как сам тестируемый сценарий. Там дублирования нет, и прямой `jwtService.generateAccessToken` в остальных тестах правильный (быстрее, без rate-limit).

**Дублирующиеся тесты целиком:**
- `PayoutBatchFlowTest.schedulePayouts_shouldCreatePayoutBatches` (`:44-72`) — тот же сценарий, что `PayoutBatchAdminFlowTest.scheduler_aggregatesMultiplePayoutsPerInspector` (`:71-99`): 2 подборщика, N выплат, проверка сумм и 2 уведомлений. Файл `PayoutBatchFlowTest` можно удалить.
- `InspectorFlowTest.registerAuthFlowTestSuccess` (`:53-72`) — первая половина `registerTwice_returnsConflict` (`:75-104`). Это допустимо, отдельный happy-path тест полезен. Оставить.

**Мёртвый код / мусор в тестах:**
- `MediaFlowTest:83-94` — три запроса, результат которых выбрасывается. Неиспользуемые импорты `CarsRecord` (`:7`) и `Assertions.as` (`:28`).
- `PurchaseFlowTest:39-41` — инжектятся `reconcileService`, `payoutBatchScheduler`, `payoutService` и нигде не используются. `:31` — дублирующий static import `USERS`.
- `PurchaseFlowTest:447` — `new AppException(new AppException(ErrorCode.BEPAID_REQUEST_FAILED).getErrorCode())` → просто `new AppException(ErrorCode.BEPAID_REQUEST_FAILED)`.
- `PurchaseFlowTest:103` — имя `initiatePurchase_reportNotPublshed_shouldSuccess`, хотя отчёт как раз `PUBLISHED` (опечатка + неверный смысл) → `initiatePurchase_publishedReport_shouldReturnRedirect`.
- `AdminAuthFlowTest:206, 218` — `System.out.println`.
- `InspectorFlowTest:23` — `notificationSender` не используется. `:124, 159` — GET отправляется с телом `RegisterInspectorRequest`.
- `ReportContentFlowTest:34` / `MediaFlowTest:36` — `private final HttpHeaders headers = new HttpHeaders()` мутируется в `setUp`. Работает только потому, что JUnit создаёт новый экземпляр класса на каждый тест. Лучше локальная переменная из хелпера.

### A-2. Что делаем с каждой группой

#### A1. `AbstractIntegrationTest` — общий контекст, общие бины, общая очистка

Закрывает строки 25, 26, 27 и часть 12 из таблицы, а также гочи 1, 3, 4, 5.

Было (в каждом из 14 классов своё):
```java
@MockitoBean private BePaidClient bePaidClient;          // только в 2 классах
@Autowired public PurchaseFlowTest(TestRestTemplate r, DSLContext dsl, ...) { ... }
@BeforeEach void setUp() { dsl.truncate(PURCHASES).cascade().execute(); /* ...ещё 10 строк */ }
```
Станет (в базовом классе, один раз):
```java
@MockitoBean protected BePaidClient bePaidClient;
@MockitoBean protected AvByParser avByParser;

@Autowired protected TestRestTemplate restTemplate;
@Autowired protected DSLContext dsl;
@Autowired protected TestNotificationSender notificationSender;

protected TestFixtures fixtures;

@BeforeEach
void resetState() {
    // 1) TRUNCATE всех таблиц PUBLIC, кроме PAINT_PANEL — одним запросом, CASCADE
    // 2) notificationSender.reset()  — новый метод: чистит messages И lastCode
    // 3) дефолтные стабы: avByParser.parse(anyString()) → TestData.CAR_PARSE_DATA,
    //    bePaidClient.createCheckout(any(), anyLong(), any()) → checkout "fake-token"
    // 4) fixtures = new TestFixtures(dsl)
}
```
Подсказка к пункту 1: `Public.PUBLIC.getTables()` → отфильтровать `PAINT_PANEL` → `dsl.truncate(tables).cascade().execute()`. По желанию добавь `.restartIdentity()`, чтобы `BIGSERIAL` стартовали с 1.

Почему это безопасно:
- JUnit 5 гарантирует, что `@BeforeEach` суперкласса выполняется **раньше** `@BeforeEach` наследника. Наследник может перестабить мок после базовых дефолтов.
- `@MockitoBean` по умолчанию сбрасывается после каждого теста (`MockReset.AFTER`), поэтому дефолтные стабы и надо ставить в `@BeforeEach`, а не один раз.
- Конструкторную инъекцию в наследниках оставляем только для специфичных бинов (`PayoutBatchScheduler`, `BePaidReconcileService` и т.п.). Её можно заменить на поле `@Autowired`: в тестах это нормальная практика.
- Константу `"test-token"` вынеси в `TestData.TELEGRAM_BOT_TOKEN` (`static final String` — это compile-time константа, её можно использовать в `@TestPropertySource`) и используй в `InspectorUtils` и `TelegramInitDataValidatorTest`.
- Убрать `@Testcontainers` (гоча 2), зафиксировать тег MinIO.

После A1 из всех наследников уходят свои `@MockitoBean`, списки truncate, `clearMessages()` и переприсваивание `restTemplate`/`dsl`.

#### A2. `TestFixtures` — фикстуры БД с дефолтами

Закрывает строки 1–6 и часть 7 таблицы.

Было (14 раз):
```java
dsl.insertInto(INSPECTORS)
        .set(INSPECTORS.TELEGRAM_USER_ID, InspectorUtils.USER_ID)
        .set(INSPECTORS.FULL_NAME, InspectorUtils.FIRST_NAME)
        .set(INSPECTORS.PHONE, "375291234567")
        .set(INSPECTORS.EMAIL, "test@test.com")
        .returning(INSPECTORS.ID).fetchOne(INSPECTORS.ID);
```
Станет:
```java
UUID inspectorId = fixtures.inspector();                                   // «главный» подборщик (USER_ID)
UUID other       = fixtures.inspector(i -> i.setTelegramUserId(SECOND_USER_ID));
UUID banned      = fixtures.inspector(i -> i.setStatus("banned"));
```
Сигнатуры, которые нужны по факту использования в тестах:
```java
UUID inspector(); UUID inspector(Consumer<InspectorsRecord> c);
UUID buyer();     UUID buyer(Consumer<UsersRecord> c);             // дефолт email: "buyer-" + UUID + "@test.com"
UUID car();                                                        // Tesla Model S 2022
UUID report(UUID inspectorId); UUID report(UUID inspectorId, Consumer<ReportsRecord> c); // сам создаёт car, дефолт PUBLISHED, 100_000
UUID purchase(UUID reportId, UUID buyerId, Consumer<PurchasesRecord> c);                  // дефолт pending, amount 100_000
UUID payout(UUID inspectorId, long amount);                        // car→report→buyer→paid purchase→payout (строка 5)
UUID payoutBatch(UUID inspectorId, Consumer<PayoutBatchesRecord> c);
UUID admin();                                                      // см. A3
```
Шаблон одного метода (остальные — по образцу):
```java
public UUID inspector(Consumer<InspectorsRecord> customizer) {
    InspectorsRecord r = dsl.newRecord(INSPECTORS);
    // r.setTelegramUserId(...); r.setFullName(...); ... — дефолты
    customizer.accept(r);
    r.store();
    return r.getId();
}
```
На что обратить внимание:
- `inspectors.telegram_user_id` и `users.email` — `UNIQUE`. У «главного» подборщика дефолт `USER_ID`, потому что тесты аутентифицируются именно им через `X-Telegram-Data`. Если в одном тесте нужен второй подборщик, `telegramUserId` передаётся явно (или бери счётчик `AtomicLong` для «безымянных»). Email покупателя — всегда уникальный дефолт.
- `purchase(reportId, buyerId, ...)` — один порядок аргументов для всех (гоча 6). Параметры, которые тест проверяет (статус, сумма, `createdAt` для reconcile), передаются через `Consumer`, и их видно в тесте.
- Дефолты фикстур держи «скучными» и не опирайся на них в ассертах (решение 1).

#### A3. `AuthTestHelper` — три вида аутентификации

Закрывает строки 7–11 таблицы.

```java
HttpHeaders buyer(UUID buyerId);          // jwtService.generateAccessToken(id, email, "BUYER")
HttpHeaders anyBuyer();                   // для проверок 403 на /admin/**
HttpHeaders inspector();                  // X-Telegram-Data для USER_ID, auth_date = now
HttpHeaders inspector(long telegramUserId);
HttpHeaders admin();                      // вставить админа + выдать ADMIN-токен на его id
HttpHeaders adminViaLogin(...);           // текущий AdminTestUtils.adminHeaders — реальный /admin/auth/login + TOTP
```
- Реальный логин с TOTP нужен только в `AdminAuthFlowTest`: там он и есть предмет теста. В `ModerationFlowTest`, `AdminInspectorFlowTest`, `PayoutBatchAdminFlowTest` хватит `admin()`: вставка в `ADMINS` + `jwtService.generateAccessToken(adminId, email, "ADMIN", 1440)`. Это экономит на каждом тесте bcrypt-`encode` в `setUp` и bcrypt-`matches` на **каждый** вызов `adminHeaders()`. Сейчас `ModerationFlowTest.deleteReport...` логинится 3 раза (`:430, 458, 472`). `adminId` обязательно настоящий (гоча 7).
- Если оставляешь реальный логин, считай bcrypt-хэш пароля один раз: `static final String ADMIN_PASSWORD_HASH = new BCryptPasswordEncoder().encode(ADMIN_PASSWORD)`, а не в каждом `@BeforeEach`.
- Имя заголовка `"X-Telegram-Data"` сейчас `private` в `TelegramAuthFilter:20`. Либо сделай константу `public`, либо заведи `TestData.TELEGRAM_HEADER`. Главное — один источник.
- `hmacSha256`/`bytesToHex` из `TelegramTestDataGenerator` (`:63-71`) переносятся в хелпер. `main()` генератора — dev-инструмент с **другим** токеном (`:36`, как в `application-local.yml`), его не смешивай с тестовым.

#### A4. `ProblemDetailAssert` — пробел: нет общего ассерта `errorCode`

Закрывает строки 22–24 таблицы.

Было (18 раз, и то через `getCode()`, то через `toString()`):
```java
assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
assertThat(response.getBody().getProperties().get("errorCode")).isEqualTo(ErrorCode.REPORT_NOT_EDITABLE.toString());
```
Станет:
```java
assertErrorCode(response, ErrorCode.REPORT_NOT_EDITABLE);
```
Главная идея: **HTTP-статус берётся из самого `ErrorCode.getStatus()`**, передавать его вторым аргументом не нужно. Так ассерт заодно проверяет, что маппинг в `ErrorCode` не разъехался с контроллерами. Сравнивай с `code.getCode()`, как делает `GlobalExceptionHandler:39`. Сейчас `toString()` совпадает с кодом только потому, что имя константы и строка кода одинаковые. Внутри сначала проверь `getBody()` на `isNotNull()`, чтобы при неожиданном 500 без тела не получить NPE.

Для unit-тестов — пара к нему:
```java
static void assertThrowsAppException(ErrorCode expected, ThrowingCallable call)
```
Он заменит три разных стиля (строка 24).

#### A5. `ReportFlowHelper` + `MediaTestHelper` — многошаговые предусловия через API

Закрывает строки 13–16 таблицы.

```java
UUID createDraftReport(HttpHeaders inspector);                 // POST /inspector/reports, assert 200
void fillAllSections(UUID reportId, HttpHeaders inspector);    // цикл из ModerationFlowTest:157-170
UUID createPendingReviewReport(HttpHeaders inspector);         // всё из ModerationFlowTest:139-192
String uploadAndConfirm(UUID reportId, UUID sectionId, String fileName, String contentType,
                        MediaKind kind, HttpHeaders inspector); // из ReportContentFlowTest:133-177
```
- `ReportContentFlowTest.uploadAndConfirmMedia` уже почти готовый общий хелпер. Перенеси его, добавив параметры `reportId` и `headers` вместо полей класса.
- В `MediaFlowTest.presignedUrl_created` / `presignedUrl_created_video` загрузка — **и есть предмет теста**, поэтому шаги presign/PUT/confirm остаются в тесте явно (решение 1). Хелпером заменяется только `setUp` (`:49-99` → `createDraftReport` + получение секции).
- Хелперу нужен `restTemplate` и `dsl` (для `sectionIds`). Можно сделать его обычным классом, который создаётся в базовом тесте, как `TestFixtures`.

#### A6. `BePaidTestHelper` — вебхуки и ответы bePaid

Закрывает строки 17–21 таблицы.

Было (7 раз):
```java
HttpHeaders headers = new HttpHeaders();
headers.set("Authorization", "Basic dGVzdDp0ZXN0");
HttpEntity<String> body = new HttpEntity<>("{\"transaction\":{\"uid\":\"unique-uid-1\",\"status\":\"successful\"," + ... , headers);
ResponseEntity<Void> response = restTemplate.exchange("/webhooks/bepaid", HttpMethod.POST, body, Void.class);
```
Станет:
```java
ResponseEntity<Void> r = bePaid.postWebhook(webhookJson("uid-1", "successful", purchaseId));
ResponseEntity<ProblemDetail> bad = bePaid.postWebhook(json, "Basic d3Jvbmc=", ProblemDetail.class);
```
- Base64 считай из тех же констант, что стоят в `AbstractIntegrationTest:74-75` (`bepaid.shop-id` / `bepaid.secret-key` = `test`), а не хардкодь `dGVzdDp0ZXN0`: поменяешь креды в одном месте — тесты не сломаются молча.
- JSON собирай через `ObjectMapper` из `Map`/record (или text block с `formatted(...)`), а не конкатенацией. Сейчас опечатка в кавычке в одном из 7 мест не видна глазу.
- Сюда же переезжает `statusResponse(token, uid, status)` из `ReconcileFlowTest:187-196`.
- Для строк 20–21 — маленькие хелперы чтения в том же классе или в `TestFixtures`: `PurchasesRecord purchase(UUID id)`, `int payoutCount(UUID purchaseId)`, `int accessTokenCount(UUID purchaseId)`. Ассерт «ни выплаты, ни токена» оставь двумя явными строками `assertThat(payoutCount(id)).isZero()`: это проверяемое поведение, прятать его в `assertNothingCreated()` не надо.

#### A7. Что оставить явным (не выносить)

- HTML-фикстуры в `AvByParserTest:16-109`. Пять почти одинаковых блоков, но разница между ними **и есть** тестовые данные: видно, какой тег убран. Можно перенести в `src/test/resources/avby/*.html`, но не генерировать программно.
- `JwtServiceTest:116-133` и `:136-153` — почти одинаковые, но проверяют разные контракты (явный TTL vs дефолт). Максимум — `@ParameterizedTest`, и то по желанию.
- `MockDataProvider`-лямбды в `CarServiceTest`/`JwtServiceTest`. Каждая описывает, какой SQL ожидается в этом сценарии. Вынести можно только сборку одностолбцового результата (строка 29): `singleValue(CARS.ID, existingId)`.
- Ассерты состояния БД после действия (`status = "paid"`, `paidAt != null`) — это суть теста.

---

## Часть B. Основной код

### B-1. Дублирование в `src/main`

1. **SHA-256 + HexFormat — 2 реализации сейчас, 3-я запланирована.**
   - `JwtServiceImpl:139-147` — `MessageDigest` + `HexFormat` (refresh-токены, `:85, :95`).
   - `PurchaseServiceImpl:263` — `DigestUtils.sha256` из commons-codec (гоча 9) + `HexFormat` (access-токены).
   - `PLAN_REPORT_VIEW.md`, `ReportAccessServiceImpl.getReportByToken` — ещё одно `HexFormat.of().formatHex(sha256(rawToken))`.
   - OTP хэшируется иначе, через `passwordEncoder` (`OtpService:49, 78`). Это bcrypt, и так и должно быть: к `TokenHasher` не относится.

   **`randomToken()` — байт-в-байт одинаковый** в `JwtServiceImpl:133-137` и `PurchaseServiceImpl:268-272`, плюс два отдельных `SecureRandom` (`JwtServiceImpl:37`, `PurchaseServiceImpl:52`).

   Станет:
   ```java
   public final class TokenHasher {            // shared/security
       public static String randomToken() { ... }       // 32 байта, Base64 URL без padding — как сейчас
       public static String sha256Hex(String raw) { ... } // lowercase hex, UTF-8 — как сейчас (решение 5)
   }
   ```
   Можно сделать Spring-бином, а не static-утилитой. Для чистой функции без зависимостей static проще. Проверка корректности: тест, что `TokenHasher.sha256Hex("abc")` равен известному hex-значению SHA-256 от `"abc"`. Тогда старые хэши в БД гарантированно совместимы.

2. **Получение email подборщика/покупателя отдельным `select`** — 4 места, по 2 на каждую таблицу:
   - `USERS.EMAIL`: `JwtServiceImpl:116-118`, `PurchaseServiceImpl:248-251`;
   - `INSPECTORS.EMAIL`: `ModerationServiceImpl:153-158`, `PayoutBatchScheduler:65-68` (в цикле, см. B-2).

   Отдельный общий «EmailLookupService» ради двух строк заводить **не надо** (правило трёх). Лучше убрать сам запрос там, где email можно взять JOIN-ом в запросе, который и так выполняется: в `PayoutBatchScheduler` (B-2.2) и в `ModerationServiceImpl.requirePendingReview`. Обрати внимание: `InspectorServiceImpl:91, 106` уже берёт `inspector.getEmail()` из загруженной записи — это правильный образец.

3. **Статусы строками, при том что enum есть.** `ReportStatus` используется в `ModerationServiceImpl` и `PurchaseServiceImpl:186`, но **не** в `ReportServiceImpl` — владельце жизненного цикла отчёта: `:188` (`"pending_review"`), `:319` (`Set.of("draft", "revision_required")`). Там же — литералы при существующих enum: `"VIDEO"` (`:175`, есть `MediaKind`) и `"BAD"` (`:281`, есть `ItemStatus`). Enum'ов нет вовсе для:

   | Будущий enum | Литералы сейчас |
   |---|---|
   | `PurchaseStatus` (pending/paid/failed) | `PurchaseServiceImpl:79, 90, 103, 156, 239`; `BePaidReconcileService:36, 52, 54` |
   | `PayoutBatchStatus` (pending/paid) | `PayoutBatchScheduler:55`; `PayoutServiceImpl:40, 43` |
   | `InspectorStatus` (pending/verified/banned) | `InspectorController:48`; `InspectorServiceImpl:87, 102, 125, 133` |
   | `MediaStatus` (pending/uploaded/ready) | `MediaServiceImpl:86`; `ReportServiceImpl:176` |
   | `ModerationAction` (approve/revise/delete) | `ModerationServiceImpl:76, 99, 115` |
   | `Role` (BUYER/ADMIN) | `OtpService:94`; `JwtServiceImpl:120`; `AdminAuthServiceImpl:55`; `SecurityConfig:53` |
   | статусы шлюза bePaid (successful/failed/expired) | `PurchaseServiceImpl:152-154`; `BePaidReconcileService:47-50` |

   Образец — `ReportStatus` (поле `code` + `getCode()`). Было → станет:
   ```java
   .and(PURCHASES.STATUS.in("pending", "paid"))
   .and(PURCHASES.STATUS.in(PurchaseStatus.PENDING.getCode(), PurchaseStatus.PAID.getCode()))
   ```
   Тестам тоже станет проще: `isEqualTo(PurchaseStatus.PAID.getCode())` вместо `"paid"` в 10+ местах.

4. **Дублирование логики «что делать со статусом платежа bePaid».** Ветвление `successful → applySuccessfulPayment / failed|expired → status=failed / иначе игнор` написано дважды: `PurchaseServiceImpl:150-161` и `BePaidReconcileService:45-57`. Копии **уже разошлись** (баг №1 ниже). Станет — один метод в `PurchaseService`, который зовут и вебхук, и reconcile:
   ```java
   void applyGatewayStatus(PurchasesRecord purchase, String gatewayStatus, String transactionUid);
   ```
   Идемпотентность (`idempotencyService.claim(uid)`) при этом тоже уезжает внутрь, в одно место.

5. **Проверки `requireXxx`.**
   - `ReportServiceImpl.getReportForModeration:202-212` делает ровно то же, что `ModerationServiceImpl.requireExistingReport:121-131`. При этом `ModerationServiceImpl.getReportDetail:50-52` вызывает **оба подряд**: один и тот же `SELECT * FROM reports WHERE id = ?` дважды. Убери `requireExistingReport(reportId)` из `getReportDetail`, `getReportForModeration` сам бросает `REPORT_NOT_FOUND`.
   - `inspectorService.findByTelegramId(telegramUser.id()).id()` — 6 раз: `ReportController:37, 50, 63, 75, 87`, `InspectorController:46`. Станет `inspectorService.requireActiveInspectorId(telegramUser.id())`: один метод, который находит подборщика **и** проверяет бан. Сейчас бан проверяется только при создании отчёта (`InspectorController:48`), см. пробел №3. Следующий уровень, по желанию, — `HandlerMethodArgumentResolver` с аннотацией `@CurrentInspector UUID inspectorId`. Сначала сделай простой метод.
   - Паттерн «проверил → обновил» (`ModerationServiceImpl.approve/requestRevision`, `InspectorServiceImpl.verifyInspector/banInspector`, `ReportServiceImpl.submitForModeration`) против паттерна «условный UPDATE + проверка числа строк» (`PayoutServiceImpl:39-48`). Второй правильнее, он не гоняется при конкурентных запросах (см. B-3). В кодовой базе уже есть готовый образец — переиспользуй его.

6. **Конструкторы: Lombok и ручные вперемешку.** `@RequiredArgsConstructor`: `CarServiceImpl`, `ModerationServiceImpl`, `OtpService`, `OtpRateLimiter`, `InspectorController`, `AdminInspectorController`, `AuthController`, `PayoutController`, `notification/impl/NotificationSender`. Ручные, которые только присваивают поля: `ReportServiceImpl:25`, `PayoutServiceImpl:22` (**поле не `final`**, `:20`), `InspectorServiceImpl:31`, `MediaServiceImpl:41`, `AdminAuthServiceImpl:35`, `IdempotencyServiceImpl:12`, `BePaidReconcileService:25`, `PayoutBatchScheduler:21`, `BePaidClient:15`, контроллеры `ReportController`, `MediaController`, `ModerationController`, `PurchaseController`, `BePaidWebhookController`, `CarController`, `AdminAuthController`, `AdminController`.

   **Правило:** Lombok там, где конструктор только присваивает. Ручной — там, где что-то вычисляется (`JwtServiceImpl:45-49` строит ключ). Гочи:
   - `PurchaseServiceImpl:55-70` использует `@Value` на параметрах. Lombok не переносит `@Value` на сгенерированный конструктор без `lombok.config` (`copyableAnnotations`). Сначала замени два `@Value` на уже существующий `BePaidProperties` (он и так есть и используется в `BePaidConfig:12`), потом Lombok. Заодно уйдёт `public final String shopId` (`:49`).
   - `BePaidClient(RestClient bePaidRestClient)` — имя параметра совпадает с именем бина. Сейчас бин `RestClient` один, так что инъекция по типу сработает при любом имени поля, но имя поля сохрани.

   Попутно: `GlobalExceptionHandler:17, 21` — одновременно `@Slf4j` и ручной `logger`, ручной не используется.

7. **Маппинг record → DTO — 4 разных стиля.** `InspectorMapper` — `@Component` с instance-методом. `CarMapper:7, 10` — `@Component` со **static**-методом (аннотация бессмысленна). Приватные `toXxxDto` в `ReportServiceImpl:326-367`. Inline-лямбды в `PurchaseServiceImpl:171-178`, `PayoutServiceImpl:72-83`, `ModerationServiceImpl:42-45, 57-61`. Предложение по приоритету — низкое:
   - плоские проекции (`PayoutBatch`, `PurchaseDto`, `ModerationQueueItemDto`) — через `fetchInto(Dto.class)`, как уже сделано в `ReportServiceImpl:246` (`MeasurementWithPanel`). Гоча: jOOQ сопоставляет по **именам колонок**, так что `INSPECTORS.FULL_NAME` → `inspectorName` потребует `.as("inspector_name")`;
   - графы (`ReportDto`) — оставить ручными приватными методами, это нормально;
   - `CarMapper` — убрать `@Component` (static-метод бин не нужен).

### B-2. Производительность

1. **`ReportServiceImpl.buildReportDto` — N+1 здесь нет.** Честная оценка (`:215-298`): секции, items (через `IN (sectionIds)`), медиа и замеры грузятся четырьмя пакетными запросами и группируются в памяти `groupingBy`. Это уже правильный подход, переписывать не нужно. Реальная проблема этих запросов — **отсутствие индексов** на `report_id`/`section_id` (п. 4 ниже). Мелочь: `getReport` делает 5 чтений без транзакции, так что снимок может быть неконсистентным. `@Transactional(readOnly = true)` на `getReport`/`getReportForModeration` это закрывает.

2. **`PayoutBatchScheduler.createMonthlyBatches` — 1 + 4·N запросов** (`:32-71`): на каждого подборщика `SELECT` невыплаченных, `INSERT` batch, `UPDATE` payouts, `SELECT` email. Станет:
   - один запрос `SELECT inspector_id, SUM(amount_byn), array_agg(id), inspectors.email ... JOIN inspectors ... WHERE payout_batch_id IS NULL GROUP BY ...` — сразу суммы, id и email;
   - в цикле останется `INSERT` batch + `UPDATE ... WHERE id IN (...)`, итого 1 + 2·N;
   - «продвинутый» вариант — полностью set-based (`INSERT ... SELECT ... GROUP BY ... RETURNING`, потом `UPDATE inspector_payouts ... FROM payout_batches`). Он красивее, но сложнее читать; для учебного проекта хватит первого.

   Уведомления в цикле — это нормально: по одному письму на подборщика, это не N+1 к БД.

3. **`ModerationServiceImpl.approve` — уведомления в цикле** (`:81-86`). К БД здесь один запрос, N+1 нет. Что можно улучшить:
   - `selectFrom(REPORT_REQUESTS)` тянет все колонки, а нужен только email → `select(REPORT_REQUESTS.EMAIL)`;
   - уведомления отправляются **внутри** транзакции (см. B-3.3).

4. **Недостающие индексы — сверено с реальными запросами.** Сейчас в миграциях только PK, `UNIQUE` и два явных индекса: `refresh_tokens_hash_idx` (`V002:40`) и `purchases_report_id_buyer_id_idx` (`V009:12`, partial). Postgres **не** создаёт индексы на FK автоматически.

   | Индекс | Какой запрос ускоряет | Приоритет |
   |---|---|---|
   | `report_section(report_id)` | `ReportServiceImpl:58-62, 157-165, 217-221` — каждое чтение/сабмит отчёта | высокий |
   | `report_section_item(section_id)` | `ReportServiceImpl:74-76` (delete), `:161`, `:225-228` | высокий |
   | `report_media(report_id)` | `ReportServiceImpl:171-177, 230-232` | высокий |
   | `paint_measurement(report_id)` | `ReportServiceImpl:118-120, 245` | средний |
   | `moderation_log(report_id)` | `ModerationServiceImpl:54-56` | средний |
   | `reports(status, created_at) WHERE deleted_at IS NULL` | очередь модерации `ModerationServiceImpl:35-41` | средний |
   | `purchases(buyer_id, created_at DESC)` | `PurchaseServiceImpl:168-170` (partial unique `(report_id, buyer_id)` по `buyer_id` не помогает — он не ведущий) | средний |
   | `purchases(created_at) WHERE status = 'pending' AND bepaid_checkout_token IS NOT NULL` | reconcile `BePaidReconcileService:35-39` | средний |
   | `UNIQUE report_access_tokens(token_hash)` | поиск по хэшу в Блоке 12 (`PLAN_REPORT_VIEW.md`) — сейчас индекса **нет вообще**, в отличие от `refresh_tokens` | высокий (к Блоку 12) |
   | `UNIQUE inspector_payouts(purchase_id)` | не скорость, а **гарантия «одна выплата на покупку» на уровне БД** (сейчас защищает только idempotency по uid, см. баг №2) | высокий |
   | `inspector_payouts(inspector_id) WHERE payout_batch_id IS NULL` | `PayoutBatchScheduler:32-43` | низкий |
   | `otp_codes(destination) WHERE consumed_at IS NULL` | `OtpService:62-68` | средний |
   | `reports(car_id)`, `reports(inspector_id)`, `refresh_tokens(user_id)` | текущими запросами **не используются** (grep: фильтров `REPORTS.CAR_ID.eq` / `INSPECTOR_ID.eq` нет). Это FK-индексы «на будущее» (поиск отчётов по машине, кабинет подборщика) | низкий |

   `report_requests(car_id)` не нужен: его покрывает `UNIQUE (car_id, buyer_id)` (`V006:9`), `car_id` там ведущий.

   Гочи миграции:
   - `CREATE INDEX CONCURRENTLY` нельзя выполнить внутри транзакции, а Flyway на Postgres оборачивает миграцию в транзакцию. На текущих объёмах хватит обычного `CREATE INDEX`.
   - Перед `UNIQUE inspector_payouts(purchase_id)` проверь на своей локальной БД, что дублей нет, иначе миграция упадёт.

5. **Батч-вставки jOOQ — уже есть там, где важно.** `createReport` (`:40-48`), `updateSection` (`:80-99`) и `updatePaintMeasurements` (`:122-139`) используют multi-row `insertInto(...).values(...).values(...)` — это один запрос, правильно. Гоча: `UpdateSectionRequest.items` и `UpdatePaintMeasurementsRequest.measurements` помечены `@NotNull`, но не `@NotEmpty`, так что пустой список проходит валидацию и `insert.execute()` вызывается без единого `values(...)`. Напиши тест с `items: []` и посмотри, что сгенерирует jOOQ. Скорее всего, нужен ранний `return` или `@NotEmpty` (если пустая секция по бизнесу недопустима — `submitForModeration` всё равно требует ≥ 1 item).

### B-3. Транзакции

1. **HTTP-вызовы внутри транзакции.**
   - `initiatePurchase` (`PurchaseServiceImpl:72-116`) — **без** `@Transactional`, и это правильно: вызов bePaid идёт вне транзакции, каждый statement коммитится сам. **Не добавляй сюда `@Transactional`.** Иначе соединение с БД будет висеть на время HTTP-запроса, а откат после успешного `createCheckout` оставит оплату в bePaid без записи у нас. Пробел — см. баг №4.
   - `BePaidReconcileService.reconcile` (`:32-60`) — **одна** транзакция на весь цикл с HTTP-вызовом на каждую покупку. Соединение держится всё время опроса, и одна ошибка `getCheckoutStatus` (`BEPAID_REQUEST_FAILED`) откатывает все уже применённые платежи этого прогона. Станет: HTTP вне транзакции, а применение результата — в отдельной короткой транзакции на каждую покупку. Это `TransactionTemplate` или вызов `@Transactional`-метода **другого** бина, например `purchaseService.applyGatewayStatus` из B-1.4. Плюс `try/catch` на каждую итерацию, чтобы одна упавшая покупка не останавливала остальные.

2. **Нет `@Transactional` там, где он нужен.**
   - `ReportServiceImpl.submitForModeration` (`:154-192`) и `updateConclusion` (`:142-152`): проверка «редактируемый ли» и `UPDATE` идут в разных автокоммитах. Два одновременных submit оба пройдут проверку. Станет `@Transactional` + условный `UPDATE ... WHERE id = ? AND status IN ('draft','revision_required')` с проверкой числа строк (образец `PayoutServiceImpl:39-48`).
   - `ModerationServiceImpl.approve/requestRevision` (`:66-103`) и `InspectorServiceImpl.verifyInspector/banInspector` (`:81-110`): `@Transactional` есть, но чтение идёт без `FOR UPDATE`. Два админа одновременно одобрят один отчёт, получатся два `moderation_log` и двойные уведомления. Решение то же — условный `UPDATE`.

3. **Уведомления внутри транзакции.** `notificationSender.notify(...)` вызывается до коммита: `ModerationServiceImpl:79, 85, 102, 118`, `InspectorServiceImpl:91, 106`, `PurchaseServiceImpl:254`, `PayoutBatchScheduler:70`. Если коммит упадёт, письмо уже ушло. Сейчас `notify` только пишет в лог, поэтому приоритет низкий. Когда подключишь реального провайдера — публикуй событие и отправляй в `@TransactionalEventListener(phase = AFTER_COMMIT)`.
   - Отдельно: `OtpService.sendOtp` (`@Transactional`, `:40`) вызывает `sendOtpAsync` (`:57`). `@Async`-задача может стартовать **до** коммита вставки OTP, хотя javadoc в `notification/impl/NotificationSender:16-17` утверждает «после коммита основной транзакции». Это неправда, лечится тем же `AFTER_COMMIT`.

4. **Self-invocation.** Приватных методов с `@Transactional` нет — хорошо. Есть потенциальная ловушка: `PurchaseServiceImpl.handleWebhook` вызывает `this.applySuccessfulPayment(...)` (`:153`). Сейчас это работает, потому что вызов уже внутри транзакции `handleWebhook`. Но если повесить на `applySuccessfulPayment` `@Transactional(propagation = REQUIRES_NEW)`, при вызове через `this` аннотация **проигнорируется** (прокси не участвует). `InspectorServiceImpl.verifyInspector → findByTelegramId` — тоже self-call, там безвредно.

### B-4. Мёртвый код, опечатки, зависимости

**Опечатки в именах:**

| Что | Где | Можно переименовать свободно? |
|---|---|---|
| `NOT_ALLOWDED_MEDIA_TYPE` | `ErrorCode:107-108`, `MediaServiceImpl:56` | **нет** — это `errorCode` в ответе API (гоча 10). Меняй константу и строку только вместе с фронтом, или оставь строку старой и переименуй только Java-константу |
| `ModerationHistroyEntryDto` | `admin/dto/`, `ModerationServiceImpl:4, 54, 57`, `AdminReportDetailDto` | да |
| `generatePresignateUrl` | `MediaService:9`, `MediaServiceImpl:49`, `MediaController:27` | да |
| `cardId` | `InspectorController:52`, `CarController:32-36` (`@PostMapping("/{cardId}")`) | да (имя плейсхолдера на URL не влияет) |
| `reportid` | `ReportService:13-16`, `ReportServiceImpl:104, 143, 155` | да |
| `paylaod`, `booleanVerifyBasicAuth` | `PurchaseServiceImpl:123-150, 196` | да |
| `ConfirmUploadRequest.s3key` | `inspector/dto/ConfirmUploadRequest` | **нет** — имя JSON-поля (гоча 10) |
| `purchases_id` | `V009:23` | см. `PLAN_REPORT_VIEW.md`, гоча 2 — не трогать |

**Мёртвый код / несоответствия:**
- Неиспользуемые `ErrorCode` (grep по `src/main` и `src/test`): `OTP_SEND_FAILED`, `USER_NOT_FOUND`, `REFRESH_TOKEN_REVOKED`, `UNAUTHORIZED`, `FORBIDDEN`, `CAR_NOT_FOUND`, `REPORT_ALREADY_REVIEWED`, `PURCHASE_NOT_FOUND`. `ACCESS_TOKEN_INVALID` не трогать, это Блок 12.
- `JwtProperties.refreshTokenExpiration` (`application.yml:22` = 43200) **нигде не читается**: `JwtServiceImpl:36` хардкодит `72` часа. Плюс `AuthResponse.expiresIn` (`JwtServiceImpl:57`) заполняется **epoch-секундой истечения refresh-токена**, а `AdminAuthResponse.expiresIn` (`AdminAuthServiceImpl:57`) — длительностью access-токена в секундах. Одно имя поля, два разных смысла.
- `JwtProperties:13-17` — одновременно `@Component`, `@Configuration` и `@ConfigurationProperties`. Оставь `@ConfigurationProperties` и зарегистрируй в `@EnableConfigurationProperties` (`Application.java:14`), как остальные `*Properties`.
- Два класса с одним простым именем `NotificationSender`: интерфейс `notification/NotificationSender` и реализация `notification/impl/NotificationSender` (`:12` использует FQN интерфейса в `implements`). Реализацию переименуй в `LoggingNotificationSender`.
- Хардкод URL: `BePaidClient:27-31` (`http://localhost:8080/...`), `BePaidConfig:14`, `PurchaseServiceImpl:115`. `AppProperties` уже заводится в Блоке 12; после него — перевести на `appProperties.baseUrl()`.
- Мелочь: `};` после методов (`ReportServiceImpl:314`, `BePaidClient:55, 70`), кривые отступы импортов `JwtServiceImpl:21-22`.

**`build.gradle`:**
- `:60-61` — `implementation "org.jooq:jooq-codegen"` и `jooq-meta` нужны только генератору. Они уже объявлены в `jooqGenerator` (`:67-69`), а в `implementation` раздувают runtime-classpath/jar. **Удалить.** В `src/main` импортов `org.jooq.codegen` / `org.jooq.meta` нет.
- `:79` — `bucket4j-core` нигде не используется (grep `bucket4j|Bucket` пуст). `OtpRateLimiter` реализован на таблице `otp_rate_limits`. **Удалить** вместе с `bucket4jVersion` (`:43`).
- `:101-102` — `io.minio:minio:8.5.17` и `org.testcontainers:minio:1.20.4` с захардкоженными версиями вместо `${testcontainersVersion}`. Лучше подключить BOM `org.testcontainers:testcontainers-bom`.
- commons-codec используется, но не объявлен (гоча 9) — уйдёт после B2.

---

## Баги и пробелы, найденные попутно (чинить отдельными коммитами, тест первым)

1. **Поздний `failed`-вебхук может перевести оплаченную покупку в `failed`.** `PurchaseServiceImpl:155-158` делает `UPDATE ... SET status='failed' WHERE id=?` без условия на текущий статус. Копия в reconcile (`BePaidReconcileService:51-55`) защищена `.and(PURCHASES.STATUS.eq("pending"))`. Тест: создать `paid`-покупку → вебхук `failed` с новым uid → статус должен остаться `paid`. Лечится автоматически, если сделать B-1.4 (один метод на обе ветки).
2. **`applySuccessfulPayment` не проверяет, что покупка ещё `pending`** (`PurchaseServiceImpl:238-242`). От двойной выплаты защищает только уникальность `uid` транзакции. Второй `successful` с другим `uid` по той же покупке (повторная попытка платежа, reconcile + вебхук с разными uid) создаст вторую выплату и второй токен. Лечение: условный `UPDATE ... WHERE status='pending'` + проверка числа строк, и `UNIQUE inspector_payouts(purchase_id)` как страховка на уровне БД (B-2.4).
3. **Забаненный подборщик может редактировать и отправлять отчёты.** Бан проверяется только в `InspectorController:48` (создание). Все эндпоинты `ReportController` его пропускают. Лечится `requireActiveInspectorId` из B-1.5.
4. **Покупка, «зависшая» без токена, навсегда блокирует повторную покупку.** Если между `INSERT pending` (`PurchaseServiceImpl:86-93`) и `UPDATE token` (`:109-112`) процесс упал, остаётся `pending` без `bepaid_checkout_token`. Reconcile такие пропускает (`BePaidReconcileService:38`), а partial unique index (`V009:12-13`) не даёт купить заново. Варианты: reconcile переводит `pending` без токена старше часа в `failed`, или проверка «уже есть активная покупка» игнорирует такие записи.
5. **`verifyOtp` без `ORDER BY` берёт произвольный активный код.** `OtpService:62-68`: `LIMIT 1 FOR UPDATE` без сортировки, фильтр только по `destination` (без `channel`). Rate limit разрешает 3 отправки в час (`OtpRateLimiter:27`), поэтому у пользователя может быть до трёх активных кодов, и корректный последний код может сравниться со старым → `OTP_INVALID`. Лечение: `.orderBy(OTP_CODES.CREATED_AT.desc())` (+ по желанию фильтр по `channel`). Тест: отправить OTP дважды, верифицировать последний код.
6. **Медиа можно прикрепить к чужому отчёту.** `MediaController:23-44` не берёт `TelegramUser` и не проверяет владельца/редактируемость отчёта. `confirmUpload` не проверяет, что `s3Key` начинается с `reports/{reportId}/`. Любой зарегистрированный подборщик может залить файл в любой отчёт. Лечение: те же `requireActiveInspectorId` + `requireEditableReport` (последний сейчас `private` в `ReportServiceImpl:316` — нужен публичный метод в `ReportService`).
7. **Шедулеры не запускаются** — гоча 8.

---

## Приоритизация (эффект / трудозатраты)

| # | Шаг | Эффект | Трудозатраты |
|---|---|---|---|
| A1 | Общий `AbstractIntegrationTest`: 1 контекст, 1 TRUNCATE, reset уведомлений | **высокий** (скорость, стабильность, −14 копий) | низкие |
| A4 | `assertErrorCode` / `assertThrowsAppException` | высокий (18+7 мест) | очень низкие |
| A2 | `TestFixtures` | **высокий** (−14 копий подборщика, −4 покупки, устраняет гочу 6) | средние |
| A3 | `AuthTestHelper` + прямой ADMIN-токен | высокий (−16 копий, минус bcrypt на тест) | низкие |
| A6 | `BePaidTestHelper` | средний (8 копий в одном файле) | низкие |
| A5 | `ReportFlowHelper` / `MediaTestHelper` | средний | средние |
| A8 | Мусор в тестах + удалить `PayoutBatchFlowTest` | низкий | очень низкие |
| B1 | `build.gradle`: убрать codegen/meta/bucket4j | средний (меньше jar) | очень низкие |
| B2 | `TokenHasher` | средний (до Блока 12 — меньше работы потом) | низкие |
| B3 | Enum'ы статусов + `ReportServiceImpl` на `ReportStatus` | средний | средние |
| B4 | Единый `applyGatewayStatus` (+ баги 1, 2) | **высокий** (деньги) | средние |
| B5 | Транзакции: submit/approve/verify условным UPDATE, reconcile по одной покупке | высокий (гонки) | средние |
| B6 | `@EnableScheduling` через свойство | **высокий** (фича сейчас мертва) | низкие |
| B7 | `V010__add_indexes.sql` | средний сейчас, высокий с ростом данных | низкие |
| B8 | `requireActiveInspectorId` (+ баги 3, 6) | высокий (безопасность) | низкие |
| B9 | `PayoutBatchScheduler` 1+4N → 1+2N | низкий (раз в месяц) | низкие |
| B10 | Lombok-конструкторы, `BePaidProperties` вместо `@Value`, мапперы | низкий (единообразие) | низкие |
| B11 | Опечатки, неиспользуемые `ErrorCode`, `JwtProperties` | низкий | очень низкие |
| B12 | OTP `ORDER BY` (баг 5), зависшие покупки (баг 4) | средний | низкие |

---

## Порядок реализации (каждый шаг — отдельный коммит, компиляция + тесты зелёные)

**Шаг 0 — точка отсчёта.** `./gradlew compileJava compileTestJava`. Если есть Docker — полный `./gradlew test` и записать, что уже красное (ожидаемо `AdminAuthFlowTest`, гоча 3). Включить `logging.level.org.springframework.test.context.cache=DEBUG` и записать размер кеша контекстов (ожидаемо 3 + WebMvc-срез).

### Часть A — тесты (поведение прод-кода не меняется, риск минимальный)

1. **A1.** `AbstractIntegrationTest`: общие `@MockitoBean` + дефолтные стабы, `protected` `restTemplate`/`dsl`/`notificationSender`, `@BeforeEach resetState()` (TRUNCATE по `PUBLIC.getTables()` без `PAINT_PANEL`), `TestNotificationSender.reset()`. Из наследников удалить свои моки, truncate-списки и `clear*`. Убрать `@Testcontainers`, зафиксировать тег MinIO. **Проверка:** кеш контекстов = 1 (+ WebMvc), `AdminAuthFlowTest` зелёный.
2. **A4.** `ProblemDetailAssert` → заменить 18 inline-мест и 2 приватных `assertErrorCode`. Потом `assertThrowsAppException` → 7 мест.
3. **A2.** `TestFixtures` — сначала `inspector()`, заменить 14 мест. Коммит. Потом `buyer/car/report/purchase/payout/payoutBatch` — заменить в `Purchase/Reconcile/Payout*`. Коммит.
4. **A3.** `AuthTestHelper` + `TestData` (константы). `AdminTestUtils` остаётся только для `AdminAuthFlowTest` (или вливается в хелпер как `adminViaLogin`).
5. **A6.** `BePaidTestHelper` → `PurchaseFlowTest`, `ReconcileFlowTest`.
6. **A5.** `ReportFlowHelper`/`MediaTestHelper` → `ModerationFlowTest`, `ReportContentFlowTest`, `MediaFlowTest` (`setUp`), `InspectorReportFlowTest`.
7. **A8.** Удалить `PayoutBatchFlowTest`, мёртвый код из A-1, переименовать тест `PurchaseFlowTest:103`.

### Часть B — основной код

8. **B1.** `build.gradle`: удалить `jooq-codegen`/`jooq-meta` из `implementation`, удалить `bucket4j`. `compileJava` + тесты.
9. **B2.** `TokenHasher` + unit-тест на известный hex. Перевести `JwtServiceImpl`, `PurchaseServiceImpl` (и `ReportAccessServiceImpl` из Блока 12, если он уже есть). Импорт commons-codec уходит.
10. **B6.** `@EnableScheduling` в отдельном `@Configuration` с `@ConditionalOnProperty("app.scheduling.enabled")`: `true` в `application.yml`, `false` в тестах (`@TestPropertySource` базового класса).
11. **B3.** Enum'ы статусов по одному за коммит: `ReportStatus` в `ReportServiceImpl` (+ `MediaKind`/`ItemStatus` вместо `"VIDEO"`/`"BAD"`), затем `PurchaseStatus`, `PayoutBatchStatus`, `InspectorStatus`, `MediaStatus`, `ModerationAction`, `Role`. Тесты можно перевести на enum'ы в том же коммите.
12. **Баги 1–2 + B4.** Сначала два падающих теста (поздний `failed` после `paid`; второй `successful` с другим uid). Потом `applyGatewayStatus` в `PurchaseService`, вызов из `handleWebhook` и `reconcile`, условный `UPDATE ... WHERE status='pending'`.
13. **B7.** `V010__add_indexes.sql` (таблица из B-2.4). `UNIQUE inspector_payouts(purchase_id)` — после шага 12.
14. **B5.** Транзакции: `submitForModeration`/`updateConclusion` → `@Transactional` + условный UPDATE. `approve/requestRevision/verify/ban` → условный UPDATE. `reconcile` → HTTP вне транзакции, короткая транзакция на покупку, `try/catch` на итерацию. Для каждого — тест «второй вызов → 409» (многие уже есть: `ModerationFlowTest:343`, `AdminInspectorFlowTest:124, 165`, `ReportContentFlowTest:365`).
15. **Баги 3, 6 + B-1.5.** `InspectorService.requireActiveInspectorId`, перевести `ReportController`/`InspectorController`. Добавить проверку владельца в `MediaController`/`MediaService`. Тесты: забаненный не может `PUT section` (403 `INSPECTOR_BANNED`), чужой подборщик не может presign в чужой отчёт. Убрать двойной `SELECT` в `ModerationServiceImpl.getReportDetail`.
16. **Баг 5, баг 4.** `ORDER BY created_at DESC` в `verifyOtp` + тест. Политика для `pending` без токена.
17. **B9.** `PayoutBatchScheduler`: GROUP BY + JOIN email. Существующий тест `PayoutBatchAdminFlowTest.scheduler_aggregatesMultiplePayoutsPerInspector` — страховка.
18. **B10.** `BePaidProperties` вместо `@Value` в `PurchaseServiceImpl`, затем `@RequiredArgsConstructor` там, где конструктор только присваивает. `CarMapper` без `@Component`. Лишний логгер в `GlobalExceptionHandler`.
19. **B11.** Переименования из таблицы B-4 (только те, что «да»). Удалить неиспользуемые `ErrorCode`. `JwtProperties` → читать `refreshTokenExpiration`. Переименовать реализацию `NotificationSender` в `LoggingNotificationSender`.

**После каждого шага:** `./gradlew compileJava compileTestJava`; где есть Docker — `./gradlew test`.
