# Финальный чек-лист перед завершением проекта

> ⚠️ Документ исторический (2026-09-26). Источник истины по бэкенд-задачам — `BACKEND_TODO.md`. Устарело: `@EnableScheduling` включён, `UnisenderProperties`/`AppProperties` есть, Блок 12 смержен (PR #10).

Аудит кода против `IMPLEMENTATION_PLAN.md` (состояние на 2026-09-26, ветка `main`, после merge PR #9 admin-panel).
Текущая работа — Блок 12 (`PLAN_REPORT_VIEW.md`): пока добавлен только `ErrorCode.ACCESS_TOKEN_INVALID`.

Легенда: ✅ сделано · 🟡 сделано частично / с отклонениями · ❌ не сделано

---

## 1. Статус по блокам

| Блок | Статус | Комментарий |
|---|---|---|
| 0. Фундамент | 🟡 | Flyway (V001–V009), jOOQ, `GlobalExceptionHandler` на `ProblemDetail` — есть. Таблицы `notifications` нет. `JwtProperties`/`S3Properties`/`BePaidProperties`/`TelegramProperties` есть, `UnisenderProperties` и `AppProperties` нет |
| 1. Auth покупателя | 🟡 | OTP send/verify/refresh работают. JWT подписан **HMAC (HS)** секретом из `application.yml`, а не RS256 из плана. Нет `/auth/logout` |
| 2. Auth админа | ✅ | email + BCrypt + TOTP, отдельный `adminChain` |
| 3. Auth подборщика | 🟡 | Telegram HMAC-фильтр, `/inspector/register`, `GET /inspector/` — есть. `GET /inspector/demand` **нет** |
| 4. Уведомления | ❌ | `NotificationSender` только пишет в лог (`TODO: Интеграция с реальным SMS/Email провайдером`). UniSender, retry и запись в `notifications` не сделаны |
| 5. Авто + av.by | ✅ | `AvByParser`, `findOrCreateByUrl`, `GET /cars/search`, `POST /cars/{carId}` (запрос на отчёт) |
| 6. Медиа | 🟡 | Presigned PUT + confirm (HEAD) есть. Нет: лимитов размера, проверки владельца отчёта, очистки orphan-файлов, `VideoProcessingWorker`, `/internal/media/{id}/processed` |
| 7. Отчёты | 🟡 | Создание, секции, ЛКП, заключение, submit — есть. Нет: `GET /reports?carId=` для покупателя, уведомления админу при submit, UNIQUE `(car_id, inspector_id)` |
| 8. Модерация | ✅ | queue / detail / approve / revise / delete (через `POST .../delete` вместо `DELETE`, это нормально) + уведомления ожидающим |
| 9. Платежи bePaid | 🟡 | Checkout, вебхук + идемпотентность, payouts, reconcile, месячные batch-выплаты — есть. **Расписание не включено** (см. 2.1), URL-ы в `BePaidClient` захардкожены на `localhost` |
| 10. Rate limiting | 🟡 | OTP rate limit есть. `ApiRateLimitFilter` (60 req/min по IP) **нет** |
| 11. Admin панель | ✅ | верификация/бан подборщиков, payouts/batches |
| 12. Просмотр отчёта | ❌ → в работе | по `PLAN_REPORT_VIEW.md` |
| 13. Тесты | 🟡 | ~95 тестов, покрыты основные флоу. Нет `ReportAccessFlowTest` (придёт с Блоком 12), нет теста «опубликованный отчёт нельзя редактировать» |

---

## 2. Критично: без этого проект нельзя считать рабочим

### 2.1. Нет `@EnableScheduling` — ни один `@Scheduled` не запускается
`Application.java` содержит `@EnableAsync`, а `@EnableScheduling` нигде в `src/` нет. В итоге:
- `BePaidReconcileService` (каждые 15 мин) **не работает**, и покупатель, закрывший окно bePaid, навсегда упирается в partial UNIQUE `purchases_report_id_buyer_id_idx` (`status IN ('pending','paid')`). Это ровно тот сценарий, от которого reconcile и должен защищать (см. «Нетривиальные моменты» в `IMPLEMENTATION_PLAN.md`);
- `PayoutBatchScheduler` (1-го числа) **не работает**.

Тесты этого не ловят, потому что вызывают методы напрямую.
**Что сделать:** добавить аннотацию. Для тестов стоит отключить расписание через property (`@ConditionalOnProperty` или отдельный конфиг-класс), чтобы задачи не стартовали сами посреди теста.

### 2.2. Медиа: нет проверки владельца отчёта
`MediaController` (`/inspector/media/presigned-url/{reportId}`, `/confirm-upload/{reportId}`) не берёт `TelegramUser` и не проверяет, что отчёт принадлежит этому подборщику и находится в `draft`/`revision_required`. Сейчас **любой** зарегистрированный подборщик может загрузить файлы в чужой отчёт, в том числе в уже опубликованный и купленный.
**Что сделать:** в `MediaService` использовать ту же проверку, что `requireEditableReport` в `ReportServiceImpl` (например, вынести её в публичный метод `ReportService`). Плюс проверять, что `sectionId` относится к этому `reportId`, а `s3Key` в confirm начинается с префикса этого отчёта. Иначе через confirm можно привязать чужой ключ.

### 2.3. Ссылка на купленный отчёт не доходит до покупателя
Это уже учтено в `PLAN_REPORT_VIEW.md`, решение №4. Сюда относится и второй слой проблемы:
- вход по OTP через **телефон** создаёт `users` без `email`, а `applySuccessfulPayment` отправляет письмо только при `email != null`. Такой покупатель заплатит и **ничего не получит**;
- даже при исправлении №4 отправка пока только логируется (Блок 4 не сделан).

**Что сделать (варианты):** (а) отправлять SMS, если email нет; (б) сохранять email покупателя в `purchases` при `POST /purchases`; (в) добавить `GET /purchases/{id}/view` под JWT, чтобы покупатель мог открыть отчёт из истории покупок без письма. Вариант (в) самый надёжный, его стоит сделать в любом случае.

### 2.4. Покупатель не может найти отчёт для покупки
`GET /cars/search?vin=` возвращает `CarDto` без отчётов, а `GET /reports?carId=` (Блок 7) не реализован. Получается, у покупателя нет легального пути узнать `reportId`, чтобы вызвать `POST /purchases`.
**Что сделать:** публичный или JWT-эндпоинт со списком опубликованных отчётов по машине. Это превью без контента: id, дата, цена, подборщик/компания, `version_no`. Отдельная DTO, как в решении №1 из `PLAN_REPORT_VIEW.md`.

### 2.5. Реальная отправка уведомлений (Блок 4)
Без неё не работают OTP (пользователь не получит код), ссылка на отчёт и все уведомления модерации.
**Что сделать:** `UniSenderClient` на `RestClient` (email + SMS), `UnisenderProperties` (ключ уже есть в `application.yml`), retry на 5xx. Текущую лог-реализацию оставить под профилем `local`, а в тестах использовать `TestNotificationSender`.

---

## 3. Важно: безопасность и корректность

| # | Проблема | Где | Что сделать |
|---|---|---|---|
| 3.1 | JWT-секрет захардкожен в `application.yml` (`this-is-a-very-long-secret-key...`) | `application.yml:20`, `JwtProperties` | Брать из env `${JWT_SECRET}` без дефолта в prod-профиле. Либо довести до RS256, как в плане (ключи base64 в env). Минимум — убрать секрет из репозитория |
| 3.2 | Подборщик со статусом `pending` может создавать отчёты (проверяется только `banned`) | `InspectorController.reports` | Разрешать только `verified`. Иначе верификация в админке ничего не ограничивает |
| 3.3 | Нет UNIQUE `(car_id, inspector_id) WHERE deleted_at IS NULL` | `reports` | Новая миграция `V010` + проверка в `createReport` (дубли отчётов от одного подборщика) |
| 3.4 | Нет лимитов размера файла (фото < 20MB, видео < 500MB) | `MediaServiceImpl` | Проверять `contentLength` из `headObject` в confirm, при превышении удалять объект и отдавать ошибку. В presigned PUT можно зашить `contentLength` |
| 3.5 | `fileName` из запроса попадает в S3-ключ без санитизации | `MediaServiceImpl.buildS3key` | Генерировать имя самим (UUID + расширение по `contentType`) |
| 3.6 | `BePaidClient` хардкодит `http://localhost:8080/...` для notification/return URL | `BePaidClient.createCheckout` | Использовать `AppProperties.baseUrl()` (он появится в Блоке 12). В проде вебхук на localhost не придёт вообще |
| 3.7 | `ApiRateLimitFilter` не сделан | Блок 10 | bucket4j + `ConcurrentHashMap<ip, Bucket>`, 429 + `Retry-After`. Особенно нужен на `/reports/view` (перебор токенов) и `/webhooks/**` |
| 3.8 | Нет `@EnableScheduling`-безопасности при нескольких инстансах | reconcile / batch | Для MVP с одним инстансом ок. Иначе ShedLock или `pg_try_advisory_lock` |
| 3.9 | Видео навсегда остаётся `pending`: воркера нет, а submit принимает `pending` | `ReportServiceImpl.submitForModeration` | Для MVP осознанно принять и зафиксировать. Либо сделать минимальный `/internal/media/{id}/processed`, либо сразу ставить видео `ready` при confirm |
| 3.10 | `GlobalExceptionHandler` обрабатывает только `AppException`, catch-all есть в `ValidationExceptionHandler` | `shared/exception` | Проверить, что неожиданные ошибки отдают единый `ProblemDetail` без stacktrace. Добавить `traceId` из плана |

---

## 4. Функциональные хвосты из плана (желательно)

- `GET /inspector/demand`: список `report_requests`, сгруппированный по `car_id` с сортировкой по числу ожидающих. Это главный инструмент подборщика для выбора, какую машину проверять.
- Уведомление админу при `submitForModeration` (`sendNewReportForReview`).
- Уведомление подборщику о продаже (`sendReportPurchased`) в `PayoutService.createPayout`.
- `cleanOrphanFiles()`: удалять объекты в S3 старше 24 ч без записи в `report_media`.
- Таблица `notifications` + запись каждой отправки (аудит «почему не пришло письмо»).
- `POST /auth/logout`: отзыв refresh-токена.
- Блокировка редактирования после первой продажи: сейчас опубликованный отчёт неизменяем вообще (approve/revise работают только из `pending_review`), так что требование выполнено неявно. Зафиксировать это тестом (`ReportEditLockTest`: published → `PUT .../sections/...` → 409 `REPORT_NOT_EDITABLE`).
- Админский «отозвать ссылку» (`revoked_at`), см. решение №6 в `PLAN_REPORT_VIEW.md`.

---

## 5. Эксплуатация и «упаковка» проекта

- **Dockerfile** для приложения + сервис `app` в `docker-compose.yml`. Сейчас там только postgres и pgadmin. Заодно добавить MinIO, чтобы `docker compose up` поднимал всё окружение.
- **Профиль `prod`** (`application-prod.yml`): все секреты из env без дефолтов, `app.base-url` — реальный домен.
- **Actuator** (`/actuator/health`) для healthcheck в compose/деплое.
- **Sentry**: секция `sentry:` в `application.yml` есть, а зависимости `io.sentry:sentry-spring-boot-starter-jakarta` нет. Либо подключить, либо убрать конфиг.
- **OpenAPI** (`springdoc-openapi-starter-webmvc-ui`): Swagger UI для фронта и Telegram Mini App. Без него фронтенду придётся читать контроллеры.
- **CI** (GitHub Actions): `./gradlew test` на каждый PR. Testcontainers в GitHub Actions работают из коробки.
- **README**: как поднять локально, какие env нужны (сверить с `env.example`), схема ролей и флоу покупки.
- **Уборка корня репозитория**: 13 `PLAN_*.md`/`*_PLAN.md` лежат untracked. Решить, что закоммитить (например, в `docs/`), а что удалить. Добавить `.nessy/` и `implementation/` в `.gitignore` или закоммитить осознанно.
- **Мелочи в коде**: опечатки `NOT_ALLOWDED_MEDIA_TYPE`, `ModerationHistroyEntryDto`, `generatePresignateUrl`, `@PathVariable UUID cardId`; `@RequestMapping("inspector/reports")` без ведущего `/`; `REPORT_ACCESS_TOKENS.PURCHASES_ID` (гоча №2 в `PLAN_REPORT_VIEW.md`).

---

## 6. Рекомендуемый порядок

1. **Закончить Блок 12** по `PLAN_REPORT_VIEW.md` (сюда же входит `AppProperties`).
2. **`@EnableScheduling`** (2.1): одна строка плюс отключение в тестах, а эффект огромный.
3. **Проверка владельца в медиа** (2.2) + `verified`-проверка подборщика (3.2) + тесты на 403.
4. **Список отчётов по машине** (2.4) и **`GET /purchases/{id}/view`** (2.3): замыкают путь покупателя «нашёл → купил → посмотрел».
5. **`BePaidClient` на `AppProperties`** (3.6) и **JWT-секрет из env** (3.1).
6. **UniSender** (2.5).
7. **`ApiRateLimitFilter`** (3.7), лимиты/санитизация файлов (3.4, 3.5), миграция UNIQUE для отчётов (3.3).
8. `/inspector/demand` и недостающие уведомления (раздел 4).
9. Упаковка (раздел 5): Dockerfile, prod-профиль, OpenAPI, CI, README.

Минимально достаточный MVP — пункты 1–6. Всё остальное относится к «прод-готовности» и удобству.
