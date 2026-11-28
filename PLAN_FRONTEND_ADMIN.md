# План админ-панели (`frontend/apps/admin`)

> **Правило для агентов: ничего не запускать.** Не поднимать dev-серверы (`npm run dev:*`, `vite`, `vite preview`), не открывать браузеры (в том числе headless Chrome/Firefox ради скриншотов), не стартовать заглушки бэкенда и любые фоновые процессы, не ходить `curl` на локальные порты. Проверка только статическая: `npm run typecheck`, `npm run build`, юнит-тесты (vitest). Всё, что требует живого приложения (визуальная проверка, прокси на бэкенд, MSW в браузере, критерии вида «запускается на localhost:5174»), делает и отмечает пользователь сам.
> Причина: в песочнице агент не может убить фоновые процессы (порты 5174 и 8080 остаются занятыми, Spring Boot потом не стартует), а браузер в ней не запускается.

## Контекст

Бэкенд админки собран за три блока: авторизация (`PLAN_ADMIN_AUTH.md`), модерация (`PLAN_MODERATION.md`) и верификация подборщиков с выплатами (`PLAN_ADMIN_PANEL.md`). В `PLAN_FRONTEND.md` (раздел «Сводка», пункт «Порядок приложений») админка стоит первой среди приложений, сразу после DS-1. Этот документ проверяет, насколько она готова по коду: какие эндпоинты есть, что именно они отдают, где админке не хватает данных. По итогам проверки админка разбита на фичи ADM-1…ADM-17.

Общий стек и монорепозиторий описаны в `PLAN_FRONTEND.md`, токены и компоненты — в `PLAN_FRONTEND_DESIGN.md`. Здесь они не повторяются, только уточняются для админки.

Состояние кода проверено на 2026-09-27 и повторно сверено 2026-09-29 (коммит `153ef5c`). Ссылки `файл:строка` даны относительно `src/main/java/by/marketplace/` **бэкенд-репозитория**, если не сказано иное. Фронт живёт в отдельном репозитории, пути `frontend/...` читать относительно его корня.

## Решения 2026-09-29

1. **UI — тот же shadcn из `packages/ui`, что у покупателя. MUI не используется.** Цель — самый простой кит: ничего нового не ставим. Таблицы — обычный `Table` из shadcn, поиск/сортировка/пагинация на клиенте, без DataGrid и TanStack Table. Из shadcn дополнительно берутся `Dialog`, `Tabs`, `Textarea`, `Table`, `DropdownMenu`. CSS layers больше не нужны.
2. **Адрес — поддомен `admin.site.by`**, отдельный `server` в nginx со своим `location /api/` (same-origin, CORS не нужен). localStorage админки изолирован от сайта покупателя.
3. **Дополнительной защиты на nginx нет** (ни basic-auth, ни IP). Поэтому rate limit на `/admin/auth/**` (BE-11) поднимается в приоритете: это единственная защита от перебора.
4. **Удаление опубликованного отчёта = снятие с продажи.** Купить его больше нельзя, уже купившие сохраняют доступ, возврата денег нет (BE-13).
5. **Десктоп + модерация с телефона.** Все экраны свёрстаны под десктоп, но очередь и карточка отчёта с действиями удобны на телефоне (ADM-5, ADM-6, ADM-8).
6. **Админка делается первой после DS-1**, до приложения покупателя: её бэкенд почти готов.
7. **`ReportView` в карточке модерации берётся как есть.** Дизайн экрана отчёта обсуждается в самом конце, после редизайна админка получит его автоматически.

Легенда: ✅ бэкенд готов · 🟡 работает, но с оговорками · ❌ на бэкенде нет

---

## 1. Роль админа и карта экранов

### Кто админ и что он делает

Админ — основатель платформы, один человек. Работает в основном с десктопа, но модерирует и с телефона (решение 5). Ему нужно:

1. **Пропускать контент.** Каждый отчёт перед продажей проходит ручную модерацию: одобрить, вернуть на доработку с причиной или удалить.
2. **Управлять подборщиками.** Верифицировать новых после регистрации в Mini App, банить недобросовестных.
3. **Платить подборщикам.** Раз в месяц бэкенд собирает начисления (80% от цены продажи) в батчи. Админ переводит деньги вне системы и отмечает батч оплаченным.
4. **Разбирать инциденты** (сейчас ❌ нет API): покупатель заплатил и не получил ссылку, нужно отозвать ссылку, платёж завис в `pending`.

### Роуты

| Роут | Экран | Доступ | API | Статус |
|---|---|---|---|---|
| `/login` | Вход: email, пароль, TOTP-код | гость | `POST /admin/auth/login` | ✅ |
| `/setup-totp` | Первый вход: QR для Google Authenticator и подтверждение кодом | гость | `POST /admin/auth/setup-totp`, затем `login` | ✅ |
| `/` | Редирект на `/moderation`, позже дашборд | админ | `GET /admin/stats` | ❌ (BE-6) |
| `/moderation` | Очередь модерации | админ | `GET /admin/reports/queue` | ✅ |
| `/reports/:id` | Карточка отчёта: полный отчёт, история модерации, действия | админ | `GET /admin/reports/{id}`, `POST .../approve\|revise\|delete` | 🟡 нет контекста карточки (BE-2); URL медиа готов (BE-1 ✅) |
| `/reports` | Реестр всех отчётов с фильтрами | админ | `GET /admin/reports` | ❌ (BE-5) |
| `/inspectors` | Подборщики: вкладки по статусу, верификация, бан | админ | `GET /admin/inspectors`, `POST .../verify\|ban` | ✅ |
| `/payouts` | Батчи выплат: к оплате и оплаченные | админ | `GET /admin/payouts`, `POST .../pay` | ✅ (батчи создаются 1-го числа, `@EnableScheduling` включён) |
| `/purchases` | Покупки и платежи, отзыв ссылки | админ | `GET /admin/purchases` и др. | ❌ (BE-7) |
| `*` | 404 | все | — | — |

Навигация (левое меню): Модерация (со счётчиком очереди), Отчёты, Подборщики (со счётчиком `pending`), Выплаты (со счётчиком `pending`), Покупки. Пункты, для которых нет бэкенда, не показываются, пока не готова соответствующая фича: их включает feature-флаг в конфиге приложения.

### Основные сценарии

**С1. Первый вход и настройка TOTP.**
Аккаунт админа создаётся вручную SQL-вставкой в `admins` с bcrypt-хешем. Эндпоинта регистрации нет, и он не нужен. `totp_secret = NULL`.
1. `/login`: админ вводит email и пароль. Кода у него ещё нет, поэтому он переходит по ссылке «Первый вход — настроить 2FA» на `/setup-totp`. Второй путь: он ввёл что-то в поле кода, получил `409 ADMIN_TOTP_NOT_CONFIGURED`, и фронт сам перевёл его на `/setup-totp`, передав email и пароль через state роутера (только в памяти).
2. `/setup-totp`: `POST /admin/auth/setup-totp {email, password}` возвращает `{secret, otpAuthUrl}`. Фронт рисует QR по `otpAuthUrl` и показывает `secret` текстом для ручного ввода.
3. Админ сканирует QR и вводит 6-значный код. Фронт сразу вызывает `POST /admin/auth/login` с тем же email и паролем и этим кодом. Успешный ответ одновременно подтверждает, что QR отсканирован правильно, и открывает сессию. Админ попадает на `/moderation`.
4. Важно: бэкенд сохраняет секрет **сразу** на шаге 2 (`AdminAuthServiceImpl.java:68-69`) и без подтверждения. Если админ закроет вкладку, не отсканировав QR, повторный `setup-totp` вернёт `409 ADMIN_TOTP_ALREADY_CONFIGURED`, и войти будет нельзя. Лечится только SQL: `UPDATE admins SET totp_secret = NULL WHERE email = …`. Поэтому экран обязан предупредить: «QR показывается один раз, не закрывайте страницу до ввода кода». Нормальное решение на бэкенде описано в BE-11.

**С2. Обычный вход.** `/login`: email, пароль и код. Ответ `{accessToken, expiresIn: 86400}`. Токен живёт 24 часа, refresh нет (см. 2.3). Когда токен истекает, админ снова вводит пароль и код.

**С3. Разбор очереди модерации.**
1. `/moderation` показывает список `pending_review` от старых к новым. Сортировка на бэкенде идёт по `reports.created_at`, а не по дате отправки (гоча 5).
2. Клик по строке открывает `/reports/:id`. Там отчёт через общий `ReportView`, справа панель с метаданными, историей и кнопками.
3. Действия:
   - **Одобрить.** Короткое подтверждение, затем `POST .../approve`. Отчёт получает статус `published`, подборщику и всем, кто ждал отчёт по этой машине, уходит email.
   - **Вернуть на доработку.** Диалог с обязательной причиной, затем `POST .../revise {reasonText}`. Причина уходит подборщику в письме.
   - **Удалить.** Необратимо. Диалог с обязательной причиной и подтверждением вводом слова, затем `POST .../delete {reasonText}`.
4. После действия фронт переходит к следующему отчёту в очереди или возвращается в очередь, если отчётов больше нет.

**С4. Верификация и бан подборщика.**
1. `/inspectors?status=pending` — новые подборщики (ФИО, телефон, email, Telegram ID).
2. Админ проверяет человека вне системы (звонок, документы) и нажимает «Верифицировать» → `POST .../verify`. Подборщику уходит email.
3. Бан: на любой вкладке, кроме `banned`, нажать «Забанить», ввести обязательную причину, подтвердить → `POST .../ban {reason}`. Разбана через API нет.
4. Честное предупреждение в диалоге бана. Сейчас бан **только** запрещает создавать новые отчёты (`inspector/controller/InspectorController.java:48-50`). Уже опубликованные отчёты продолжают продаваться, начисления идут, редактировать и отправлять существующие черновики забаненный подборщик тоже может (гоча 7).

**С5. Ежемесячные выплаты.**
1. 1-го числа в 00:00 `PayoutBatchScheduler` создаёт по батчу на каждого подборщика с неоплаченными начислениями (`@EnableScheduling` включён в `Application.java:15`).
2. `/payouts?status=pending`: кому (ФИО, email), за какой период и сколько. Итог по вкладке считается на клиенте.
3. Админ переводит деньги вне системы. Реквизитов подборщика в системе нет (BE-10), их придётся брать из переписки.
4. «Отметить оплаченным», подтверждение с суммой и ФИО → `POST /admin/payouts/{id}/pay`. Батч переходит в `paid`, `paidAt` = now. Действие необратимо, отмены нет.

---

## 2. Справочник API админки

### 2.1. Общие правила

- **Базовый URL.** В dev Vite проксирует `/api/*` → `http://localhost:8080/*` и срезает префикс, так же как `apps/web/vite.config.ts`. Админка работает на порту 5174. В prod — `admin.site.by`: nginx раздаёт SPA и проксирует `location /api/ { proxy_pass http://api:8080/; }` на том же origin. **CORS для админки не нужен** (см. BE-12a).
- **Авторизация.** Заголовок `Authorization: Bearer <accessToken>`. Все `/admin/**`, кроме `/admin/auth/**`, требуют `ROLE_ADMIN` (`config/SecurityConfig.java:48-53`).
- **Формат данных.** `UUID` передаётся строкой. `OffsetDateTime` и `Instant` — строками ISO-8601 (Jackson по умолчанию, обычно в UTC с `Z`). Показывать в `Europe/Minsk` через `Intl.DateTimeFormat('ru-RU')`. **Все денежные поля (`priceByn`, `amountByn`) в копейках** (`BIGINT`, см. `PLAN_BEPAID.md` и `packages/ui/src/report/status.ts:56`, `formatPrice(kopecks)`).
- **Успешные ответы без тела.** `approve`, `revise`, `delete` и `pay` отвечают `200 OK` **с пустым телом**, а не `204` (`admin/controller/ModerationController.java:40,50,60`, `purchase/controller/PayoutController.java:27`). API-клиент не должен вызывать `res.json()`, если тело пустое.
- **Пагинации, сортировки и поиска на бэкенде нет нигде.** Все списки отдаются массивом целиком. Фильтр `?status=` есть только у подборщиков и выплат, и это произвольная строка без валидации: неизвестный статус вернёт `[]`, а не 400 (`inspector/service/impl/InspectorServiceImpl.java:71`, `purchase/service/impl/PayoutServiceImpl.java:54`).

### 2.2. Ошибки: три разных формы тела

Фронт должен разбирать **все три** формы. Одной проверки `body.errorCode` недостаточно.

**Форма A — `AppException` → `ProblemDetail` с `errorCode`** (`shared/exception/GlobalExceptionHandler.java:23-50`). `Content-Type: application/problem+json`:
```json
{
  "type": "/errors/report_not_pending_review",
  "title": "Report is not pending review",
  "status": 409,
  "detail": "Report is not pending review",
  "instance": "/admin/reports/5b1c…/approve",
  "timestamp": "2026-09-27T10:15:30.123Z",
  "path": "/admin/reports/5b1c…/approve",
  "errorCode": "REPORT_NOT_PENDING_REVIEW"
}
```

**Форма A' — ошибка валидации `@Valid`** (`shared/exception/ValidationExceptionHandler.java:45-58`). Поле `errors` — массив строк вида `"поле: сообщение"`, а не объект:
```json
{
  "type": "about:blank",
  "title": "Bad Request",
  "status": 400,
  "detail": "Validation failed",
  "instance": "/admin/reports/5b1c…/revise",
  "errors": ["reasonText: must not be blank"],
  "errorCode": "BAD_REQUEST"
}
```
Непредвиденные исключения попадают в catch-all (`ValidationExceptionHandler.java:23-43`): 500, `errorCode: "INTERNAL_SERVER_ERROR"`, `detail: "An unexpected error occurred"`.

**Форма B — стандартные ошибки Spring MVC без `errorCode`.** `ValidationExceptionHandler` наследует `ResponseEntityExceptionHandler`, и его встроенные обработчики точнее, чем catch-all `Exception.class`. Поэтому получается `ProblemDetail` **без** `errorCode`, `timestamp` и `path`:
- невалидный UUID в пути (`/admin/reports/abc`) → 400, `detail: "Failed to convert 'id' with value: 'abc'"`;
- пустое или битое JSON-тело у `revise`, `delete` или `ban` → 400 (`HttpMessageNotReadableException`);
- несуществующий роут → 404 (`NoResourceFoundException`), например `GET /admin/` (старый путь удалён в B-16, см. `GET /admin/me` ниже);
- неверный метод → 405.

**Форма C — `401`/`403` из фильтров Security через `sendError`, без `ProblemDetail`.**
- `authenticationEntryPoint` → `response.sendError(401)` (`SecurityConfig.java:86-89`), `accessDeniedHandler` → `response.sendError(403)` (`SecurityConfig.java:81-84`).
- `sendError` не пишет тело сам. Контейнер делает error-dispatch на `/error` (он открыт в `defaultChain`, `SecurityConfig.java:72`), и `BasicErrorController` Spring Boot отдаёт свой JSON: `{"timestamp": "...", "status": 401, "error": "Unauthorized", "path": "/admin/reports/queue"}`. `Content-Type: application/json`, **нет `errorCode`, `type`, `title`**. Тесты проверяют только статус (`ModerationFlowTest`, `AdminAuthFlowTest:196-221`). Поэтому фронт **не должен полагаться на тело вообще**: оно может быть пустым, если поменяется конфиг или прокси.
- Когда приходит **401**: нет заголовка `Authorization` или он не `Bearer …` (`auth/JwtAuthFilter.java:41-44`); токен истёк, подпись неверна или токен не парсится (фильтр глотает `JwtException` и очищает контекст, `JwtAuthFilter.java:61-64`). Любой из этих случаев означает, что сессии нет.
- Когда приходит **403**: токен валиден, но роль не `ADMIN`, например токен покупателя с `role=BUYER` (`AdminAuthFlowTest.adminMe_shouldReturnForbidden_withBuyerJwt`). В админке это возможно, только если в хранилище по ошибке оказался чужой токен. Реакция та же, что на 401: выход и логин.

**Правило обработки 401 на фронте.** 401 возвращают и сами эндпоинты логина, **формой A** (`ADMIN_INVALID_CREDENTIALS`, `ADMIN_TOTP_INVALID`). Интерсептор «сессия истекла» не должен срабатывать на `/admin/auth/*`: там 401 означает ошибку формы. Для остальных путей: 401 или 403 → очистить сессию и отправить на `/login?returnTo=<текущий путь>` с сообщением «Сессия истекла, войдите снова».

### 2.3. Авторизация админа

#### `POST /admin/auth/login` — ✅
`auth/controller/AdminAuthController.java:24-27`, `auth/service/impl/AdminAuthServiceImpl.java:43-58`. Без JWT (`permitAll`, `SecurityConfig.java:52`).

Запрос (`auth/dto/AdminLoginRequest.java`): все три поля `@NotBlank`.
```json
{ "email": "admin@example.com", "password": "…", "totpCode": "123456" }
```
Ответ 200 (`auth/dto/AdminAuthResponse.java`):
```json
{ "accessToken": "eyJhbGciOi…", "expiresIn": 86400 }
```
`expiresIn` задан **в секундах**: `adminAccessTokenExpiration (минуты) * 60` (`AdminAuthServiceImpl.java:54-57`), в конфиге `jwt.admin-access-token-expiration: 1440` (`src/main/resources/application.yml:23`), то есть 24 часа. В JWT лежат `sub` = id админа, `email`, `role: "ADMIN"`, `iat`, `exp` (`auth/service/impl/JwtServiceImpl.java:66-76`).

Проверки идут строго в таком порядке, и это важно для UX:

| # | Условие | HTTP | `errorCode` |
|---|---|---|---|
| 0 | Пустое поле (в том числе `totpCode`) | 400 | `BAD_REQUEST` (форма A', `errors`) |
| 1 | Нет такого email (`citext`, регистр не важен) или пароль не совпал | 401 | `ADMIN_INVALID_CREDENTIALS` (`AdminAuthServiceImpl.java:86-95`) |
| 2 | Пароль верный, TOTP не настроен | 409 | `ADMIN_TOTP_NOT_CONFIGURED` (`:46-48`) |
| 3 | Неверный код (окно ±1 период по 30 с, `:97-102`) | 401 | `ADMIN_TOTP_INVALID` (`:50-52`) |

Следствия:
- Админ без настроенного TOTP **не может** отправить форму с пустым кодом: получит 400 ещё до проверки пароля. Поэтому нужна явная ссылка «Первый вход» (сценарий С1).
- `ADMIN_TOTP_NOT_CONFIGURED` приходит только после верного пароля. Значит, по этой ошибке можно безопасно переходить на `/setup-totp` с уже введёнными данными.
- Rate limit на логин не настроен (BE-11). Фронт блокирует кнопку на время запроса. Искусственных задержек не нужно.

#### `POST /admin/auth/setup-totp` — ✅
`AdminAuthController.java:29-32`, `AdminAuthServiceImpl.java:61-72`. Без JWT. **Пароль обязателен**: `auth/dto/AdminSetupTotpRequest.java`, оба поля `@NotBlank`.
```json
{ "email": "admin@example.com", "password": "…" }
```
Ответ 200 (`auth/dto/AdminTotpSetupResponse.java`):
```json
{
  "secret": "JBSWY3DPEHPK3PXPJBSWY3DPEHPK3PXP",
  "otpAuthUrl": "otpauth://totp/Marketplace%20Admin:admin%40example.com?secret=JBSWY3DP…&issuer=Marketplace+Admin&algorithm=SHA1&digits=6&period=30"
}
```
- Картинку QR бэкенд **не отдаёт**, только `otpauth://` URI (`AdminAuthServiceImpl.java:104-115`: SHA1, 6 цифр, 30 с). QR рисует фронт, например `qrcode.react`. Под QR нужно показать `secret` с кнопкой «Скопировать» для ручного ввода.
- Секрет записывается в БД **сразу** (`:68-69`), до подтверждения кодом. Второй вызов вернёт 409.
- Токен не выдаётся: после настройки нужен отдельный `login` с кодом.

| Условие | HTTP | `errorCode` |
|---|---|---|
| Пустое поле | 400 | `BAD_REQUEST` |
| Неверные email или пароль | 401 | `ADMIN_INVALID_CREDENTIALS` |
| TOTP уже настроен | 409 | `ADMIN_TOTP_ALREADY_CONFIGURED` (`:64-66`) |

#### `GET /admin/me` — текущий админ — ✅
`auth/controller/AdminController.java:22-25`. Путь **`/admin/me`**: `@RequestMapping("/admin")` + `@GetMapping("/me")`. Старый путь `/admin/` удалён (B-16), поэтому `GET /admin/` теперь вернёт 404 (форма B). Тест ходит на `"/admin/me"` (`AdminAuthFlowTest:197`).
```json
{ "id": "0b6f…", "email": "admin@example.com" }
```
| Условие | HTTP | Тело |
|---|---|---|
| Нет токена или токен невалиден | 401 | форма C |
| Токен не ADMIN | 403 | форма C |
| Админ удалён из БД, а токен ещё жив | 401 | форма A, `ADMIN_INVALID_CREDENTIALS` (`AdminAuthServiceImpl.java:80-82`) |

Фронт вызывает его при старте приложения, когда токен найден в хранилище: проверяет токен и получает email для шапки.

#### Refresh и logout — ❌
- **Refresh для админа нет.** `/auth/refresh` предназначен для покупателя: `refresh_tokens.user_id REFERENCES users(id)` (`V002__create_auth_tables.sql:33`), а `rotateRefreshToken` всегда выпускает `role "BUYER"` (`JwtServiceImpl.java:120`). Админский `login` refresh-токен не выдаёт. **Что делать фронту:** считать `expiresAt = now + expiresIn*1000` (или брать `exp` из payload JWT), за ~10 минут до истечения показать баннер «Сессия истечёт в HH:MM — сохраните работу», в момент истечения выйти сам, не дожидаясь 401. После повторного входа вернуть админа на `returnTo`.
- **Logout-эндпоинта нет**, JWT stateless. «Выход» означает удаление токена на клиенте. Сам токен остаётся валидным до `exp`, то есть до 24 часов. Это ограничение нужно принять для MVP (см. BE-11).

### 2.4. Модерация отчётов

#### Статусы отчёта и переходы

`car/enums/ReportStatus.java`: `draft`, `pending_review`, `revision_required`, `published`. В JSON это строки в нижнем регистре. Удаление — отдельный признак `reports.deleted_at`, **статус при удалении не меняется** (`PLAN_MODERATION.md`, решение 4; `admin/service/impl/ModerationServiceImpl.java:107-119`).

```
            submit (подборщик)          approve (админ)
  draft ─────────────────────► pending_review ─────────────────► published
                                   │    ▲
                  revise (админ)   │    │  submit (подборщик, повторно)
                                   ▼    │
                              revision_required

  delete (админ): из ЛЮБОГО статуса, если deleted_at IS NULL → deleted_at = now(), status тот же
```

| Действие | Разрешено из | Иначе |
|---|---|---|
| `approve` | `pending_review` и не удалён | удалён → `409 REPORT_ALREADY_DELETED`; другой статус → `409 REPORT_NOT_PENDING_REVIEW` (`ModerationServiceImpl.java:143-151`) |
| `revise` | `pending_review` и не удалён | так же |
| `delete` | любой статус, не удалён | `409 REPORT_ALREADY_DELETED` (`:133-141`) |

`REPORT_ALREADY_REVIEWED` в `ErrorCode` объявлен, но нигде не бросается.

#### `GET /admin/reports/queue` — ✅
`ModerationController.java:26-29`, `ModerationServiceImpl.java:34-46`. Только `pending_review` и `deleted_at IS NULL`, сортировка `reports.created_at ASC`, без пагинации.
```json
[
  {
    "reportId": "5b1c2f9e-…",
    "carId": "a7e0…",
    "vin": "WVWZZZ3CZHE123456",
    "make": "Volkswagen",
    "model": "Passat",
    "year": 2017,
    "inspectorId": "3c4d…",
    "versionNo": 1,
    "submittedAt": "2026-09-20T08:12:44.512Z"
  }
]
```
Оговорки (`admin/dto/ModerationQueueItemDto.java`):
- `submittedAt` на самом деле содержит `reports.created_at`, то есть дату создания черновика, а не отправки (`ModerationServiceImpl.java:36,45`). Колонки `submitted_at` нет.
- `vin`, `make`, `model`, `year` могут быть `null`: колонки `cars` nullable, а парсер av.by не всегда их находит.
- Нет имени подборщика, цены и признака «повторная отправка после доработки» (BE-3).
- `versionNo` всегда `1`: инкремента нет нигде (`PLAN_MODERATION.md`, решение 5). В UI его не показывать или показывать мелко.

#### `GET /admin/reports/{id}` — 🟡
`ModerationController.java:32-35`, `ModerationServiceImpl.java:49-64`, `car/service/impl/ReportServiceImpl.java:202-298`. Отдаёт отчёт в **любом** статусе, **включая удалённые** (это проверено тестом, `ModerationFlowTest:461`).

Ответ (`admin/dto/AdminReportDetailDto.java`; `report` имеет тип `purchase/dto/ReportViewDto.java` и собирается `purchase/mapper/ReportViewMapper.java`):
```json
{
  "status": "pending_review",
  "versionNo": 1,
  "inspectorId": "3c4d…",
  "report": {
    "id": "5b1c2f9e-…",
    "carId": "a7e0…",
    "priceByn": 5000,
    "conclusionText": "Машина в целом живая…",
    "stopFactors": ["flood_traces"],
    "sections": [
      {
        "id": "9f10…",
        "sectionKey": "EXTERIOR",
        "orderNo": 1,
        "summary": "Геометрия в норме…",
        "items": [
          { "itemKey": "geometry", "status": "OK", "comment": null },
          { "itemKey": "dents", "status": "WARN", "comment": "Вмятина ~3 см" }
        ],
        "media": [
          { "id": "m-1", "kind": "PHOTO", "url": "https://s3.hoster.by/marketplace-media/reports/5b1c…/sections/9f10…/dent.jpg?X-Amz-…", "status": "uploaded", "orderNo": 0 }
        ]
      }
    ],
    "paintMeasurements": [
      { "id": "p-1", "panelCode": "DOOR_RL", "spot": "центр", "thicknessUm": 310, "note": null }
    ],
    "globalMedia": [
      { "id": "m-9", "kind": "VIDEO", "url": "https://s3.hoster.by/marketplace-media/reports/5b1c…/walkaround.mp4?X-Amz-…", "status": "pending", "orderNo": 0 }
    ]
  },
  "history": [
    { "adminId": "0b6f…", "action": "revise", "reason": "Нет фото VIN-таблички", "createdAt": "2026-09-18T11:02:00Z" }
  ]
}
```

Что в ответе есть и чего нет:
- `history` (`admin/dto/ModerationHistroyEntryDto.java`, опечатка в имени класса): `action` ∈ `"approve" | "revise" | "delete"`, `reason` = `null` у `approve`. Сортировка по `createdAt DESC`. Отправка отчёта подборщиком в журнал **не пишется**, есть только решения админа. Вместо email админа отдаётся только `adminId`.
- **Нет `deletedAt`.** Удалённый отчёт выглядит так же, как живой. Надёжный обходной путь: `history.some(h => h.action === 'delete')`. `delete` всегда пишет журнал в той же транзакции (`ModerationServiceImpl.java:105-115`).
- **Нет данных машины** (VIN, марка, модель, ссылка av.by), **нет данных подборщика** (ФИО, контакты, статус), нет `createdAt`. Есть только `carId` (внутри `report`) и `inspectorId` (на верхнем уровне ответа) (BE-2). Пока BE-2 не готов, шапку можно собрать из строки очереди в кеше TanStack Query, если админ пришёл из очереди, а подборщика найти через кеш `GET /admin/inspectors`.
- **Медиа отдаются с `url`** (presigned GET, TTL 60 минут из `s3.presigned-url-ttl-minutes`), **`s3Key` админу не отдаётся** (BE-1 ✅). Ссылка создаётся в момент запроса карточки и протухает через час: при `onError` у `<img>`/`<video>` фронт перезапрашивает карточку. Подпись считается локально, без обращения к S3.
- `media.status`: `PHOTO` после confirm получает `"uploaded"`, `VIDEO` — `"pending"` (`inspector/service/impl/MediaServiceImpl.java:86`). Воркера нет, поэтому видео навсегда остаётся `pending` (`PLAN_FINAL_CHECKLIST.md` 3.9). `orderNo` выставляет confirm: нумерация с 0 в порядке подтверждения, отдельно внутри каждой секции и отдельно для глобальных медиа (B-11 ✅).
- `items` и `media` внутри секции отсортированы по `order_no` (B-11 ✅). `stopFactors` — это `itemKey` всех пунктов со статусом `BAD` (`:280-283`).

Ошибки: `404 REPORT_NOT_FOUND`; невалидный UUID → 400, форма B; 401/403 — форма C.

#### Переиспользование `ReportView` из `packages/ui`

`ReportView` (`frontend/packages/ui/src/report/ReportView.tsx`) принимает `ReportViewData` (`packages/ui/src/report/types.ts:50-60`) — зеркало покупательского `ReportViewDto`. Поле `report` админского ответа теперь того же типа `ReportViewDto`, что у покупателя. Что остаётся адаптировать:

| Поле | Админ `report` | `ReportViewData` | Преобразование |
|---|---|---|---|
| `media[].url` | `url: string` | `url: string` (обязательное) | без изменений; `s3Key` админу не отдаётся |
| `inspectorId`, `versionNo`, `status` | на верхнем уровне ответа, вне `report` | нет | показать в боковой панели админки |
| `media[].kind` | `string` | `'PHOTO' \| 'VIDEO'` | сузить тип (`as MediaKind`), неизвестное значение отбросить |
| `sections[].sectionKey` | `string` | `SectionKey` | сузить тип |
| `priceByn` | копейки | копейки | без изменений, `showPrice` = `true` |
| шапка | нет данных | `ReportHeader` (`carTitle`, `inspectorName`, …) | собрать из очереди, кеша подборщиков или BE-2 |

Адаптер один, в `apps/admin/src/features/report/toReportViewData.ts`: `toReportViewData(dto: AdminReportDto): ReportViewData`: берёт `dto.report` и сужает типы; `resolveUrl` не нужен, `url` приходит в ответе (BE-1 ✅). Нюансы вёрстки: `ReportView` рассчитан на мобильную ширину (`max-w-xl`). На десктопе он стоит в левой колонке, справа sticky-панель с метаданными, действиями и историей. На телефоне колонка одна: сверху статус и баннеры, затем отчёт, история свёрнута, действия — в закреплённой снизу панели (`BottomBar`). Стили: `@import "tailwindcss"`, `@import "@podbor/ui/theme.css"`, `@source` на `packages/ui/src`. MUI и CSS layers нет (решение 1).

#### `POST /admin/reports/{id}/approve` — ✅
`ModerationController.java:37-41`, `ModerationServiceImpl.java:68-87`. Тела нет. Ответ `200` без тела. Побочные эффекты: `status = published`, запись в журнал, email подборщику, email каждому из `report_requests` по этой машине.
Ошибки: `404 REPORT_NOT_FOUND`, `409 REPORT_ALREADY_DELETED`, `409 REPORT_NOT_PENDING_REVIEW`.

#### `POST /admin/reports/{id}/revise` — ✅
`ModerationController.java:43-51`, `ModerationServiceImpl.java:91-103`. Тело (`admin/dto/ReviseReportRequest.java`): `{ "reasonText": "Нет фото VIN-таблички" }`, поле `@NotBlank`, максимальной длины нет. Ответ `200` без тела. Причина уходит подборщику дословно в тексте письма.
Ошибки: `400 BAD_REQUEST` (пустая причина, форма A'), `400` без `errorCode` (нет тела, форма B), `404 REPORT_NOT_FOUND`, `409 REPORT_ALREADY_DELETED`, `409 REPORT_NOT_PENDING_REVIEW`.

#### `POST /admin/reports/{id}/delete` — ✅
`ModerationController.java:53-61`, `ModerationServiceImpl.java:107-119`. Тело (`admin/dto/DeleteReportRequest.java`): `{ "reasonText": "…" }`, `@NotBlank`. Ответ `200` без тела. Работает из любого статуса.
Последствия удаления **опубликованного** отчёта. Целевое поведение (решение 4): «снять с продажи» — купить нельзя, купившие сохраняют доступ. **Сейчас код ведёт себя наоборот** (оба пункта чинит BE-13):
- у всех, кто уже купил, ссылка перестаёт работать: `ACCESS_TOKEN_INVALID` при `reports.deleted_at IS NOT NULL` (`ReportAccessServiceImpl.java:56-61`). Возврата денег нет;
- **баг**: купить удалённый отчёт по-прежнему можно. `requirePublishedReport` проверяет только `status = published` и не смотрит `deleted_at` (`purchase/service/impl/PurchaseServiceImpl.java:214-220`). Статус при удалении не меняется.

Текст в диалоге: до BE-13 — «Купившие (N) потеряют доступ к отчёту, возврата нет»; после BE-13 — «Отчёт снимется с продажи. Купившие сохранят доступ».

Ошибки: `400 BAD_REQUEST`, `404 REPORT_NOT_FOUND`, `409 REPORT_ALREADY_DELETED`.

### 2.5. Подборщики

#### Статусы и переходы
`inspectors.status TEXT DEFAULT 'pending'` (`src/main/resources/db/migration/V004__inspector.tables.sql:16`), CHECK-ограничения нет. Значения из кода: `pending`, `verified`, `banned`.
```
  pending ──verify──► verified
     │                   │
     └──────ban──────────┴──► banned   (разбана нет; «отклонить» pending нет, только ban)
```
| Действие | Разрешено из | Иначе |
|---|---|---|
| `verify` | `pending` | `409 INSPECTOR_NOT_PENDING` (`InspectorServiceImpl.java:123-129`) |
| `ban` | `pending`, `verified` | `409 INSPECTOR_ALREADY_BANNED` (`:131-137`) |

Влияние статуса на подборщика сейчас: `banned` не может создать новый отчёт (`InspectorController.java:48-50`, `403 INSPECTOR_BANNED`). `pending` **ничего не ограничивает**: неверифицированный подборщик может создавать отчёты и отправлять их на модерацию (`PLAN_FINAL_CHECKLIST.md` 3.2). До исправления на бэкенде админке стоит показывать в карточке отчёта статус подборщика с предупреждением «подборщик не верифицирован».

#### `GET /admin/inspectors?status=` — ✅
`inspector/controller/AdminInspectorController.java:22-25`, `InspectorServiceImpl.java:70-79`. `status` необязателен: без него вернутся все. **Без `ORDER BY`**, порядок не определён, сортировать на клиенте.
```json
[
  {
    "id": "3c4d…",
    "telegramUserId": 123456789,
    "fullName": "Иван Петров",
    "phone": "+375291234567",
    "email": "ivan@example.com",
    "status": "pending"
  }
]
```
`inspector/dto/InspectorDto.java`: нет `createdAt`, нет счётчиков отчётов и продаж, нет причины бана. `telegramUserId` — `long`. Для JS безопасно: Telegram ID меньше 2^53.

#### `POST /admin/inspectors/{id}/verify` — ✅
`AdminInspectorController.java:27-33`, `InspectorServiceImpl.java:83-94`. Тела нет. **Ответ 200 с обновлённым `InspectorDto`** (перечитан из БД), его можно сразу положить в кеш. Email подборщику.
Ошибки: `404 INSPECTOR_NOT_FOUND`, `409 INSPECTOR_NOT_PENDING`.

#### `POST /admin/inspectors/{id}/ban` — ✅
`AdminInspectorController.java:35-42`, `InspectorServiceImpl.java:98-110`. Тело (`inspector/dto/BanInspectorRequest.java`): `{ "reason": "…" }`, `@NotBlank`. Обратите внимание: поле называется `reason`, а у отчётов — `reasonText`. Ответ 200 с обновлённым `InspectorDto`. Причина **не сохраняется**, она только уходит в письме (`PLAN_ADMIN_PANEL.md`, решение 3). `adminId` тоже не сохраняется.
Ошибки: `400 BAD_REQUEST`, `404 INSPECTOR_NOT_FOUND`, `409 INSPECTOR_ALREADY_BANNED`.

### 2.6. Выплаты

#### Модель
- При успешной оплате (`PurchaseServiceImpl.java:231-261`) создаётся `inspector_payouts` на `amount * 80 / 100` копеек с целочисленным делением вниз (`purchase/service/impl/PayoutServiceImpl.java:27-35`).
- `PayoutBatchScheduler.createMonthlyBatches` (`purchase/PayoutBatchScheduler.java:26-74`, cron `0 0 0 1 * ?`, часовой пояс сервера) собирает **все** начисления без батча у каждого подборщика в один `payout_batches` со статусом `pending`. Период фильтром не является: в батч попадают и более старые начисления. `periodStart` = 1-е число прошлого месяца, `periodEnd` = последний день прошлого месяца, **время = время запуска** (`:29-30`). Показывать только даты.
- Статусы батча: `pending → paid`. Других нет, отмены и частичной оплаты нет.

#### `GET /admin/payouts?status=` — ✅
`purchase/controller/PayoutController.java:19-22`, `PayoutServiceImpl.java:53-84`. Сортировка `created_at DESC`, JOIN `inspectors` за именем и email.
```json
[
  {
    "uuid": "e2a1…",
    "inspectorId": "3c4d…",
    "inspectorName": "Иван Петров",
    "inspectorEmail": "ivan@example.com",
    "periodStart": "2026-08-01T00:00:00.012Z",
    "periodEnd": "2026-08-31T00:00:00.012Z",
    "amountByn": 24000,
    "status": "pending",
    "createdAt": "2026-09-01T00:00:00.050Z",
    "paidAt": null
  }
]
```
**Идентификатор батча лежит в поле `uuid`, а не `id`** (`purchase/dto/PayoutBatch.java:7`). В `POST /admin/payouts/{id}/pay` подставляется именно `uuid`. Нет разбивки по покупкам и реквизитов для перевода.

#### `POST /admin/payouts/{id}/pay` — ✅
`PayoutController.java:24-28`, `PayoutServiceImpl.java:38-50`. Тела нет. Ответ 200 без тела. Атомарный `UPDATE … WHERE id = ? AND status = 'pending'`. `paid_at` = now, `adminId` не сохраняется, уведомления подборщику нет.
Ошибки: **`404 PAYOUT_NOT_FOUND` и для несуществующего, и для уже оплаченного батча** (`:46-48`). Фронт трактует 404 на этом эндпоинте как «батч уже оплачен или исчез», то есть обновляет список, а не показывает «не найдено».

### 2.7. Сводная таблица `errorCode` для админки

Источник — `shared/exception/ErrorCode.java`. Для каждого кода — текст для пользователя в `apps/admin/src/api/errorMessages.ts`.

| `errorCode` | HTTP | Где | Текст для админа (черновик) |
|---|---|---|---|
| `BAD_REQUEST` | 400 | любые тела с `@Valid` | «Проверьте поля формы» + подсветка по `errors[]` |
| `ADMIN_INVALID_CREDENTIALS` | 401 | login, setup-totp, `GET /admin/me` | «Неверный email или пароль» |
| `ADMIN_TOTP_INVALID` | 401 | login | «Неверный код. Проверьте время на телефоне» |
| `ADMIN_TOTP_NOT_CONFIGURED` | 409 | login | переход на `/setup-totp` |
| `ADMIN_TOTP_ALREADY_CONFIGURED` | 409 | setup-totp | «2FA уже настроена. Потеряли доступ — сброс только через БД» |
| `REPORT_NOT_FOUND` | 404 | reports/{id}/* | «Отчёт не найден» |
| `REPORT_NOT_PENDING_REVIEW` | 409 | approve, revise | «Отчёт уже не на модерации» + перезагрузка карточки |
| `REPORT_ALREADY_DELETED` | 409 | approve, revise, delete | «Отчёт уже удалён» + перезагрузка |
| `INSPECTOR_NOT_FOUND` | 404 | inspectors/{id}/* | «Подборщик не найден» |
| `INSPECTOR_NOT_PENDING` | 409 | verify | «Подборщик уже не ожидает верификации» + обновление списка |
| `INSPECTOR_ALREADY_BANNED` | 409 | ban | «Подборщик уже забанен» + обновление |
| `PAYOUT_NOT_FOUND` | 404 | payouts/{id}/pay | «Батч уже оплачен или не найден» + обновление |
| `INTERNAL_SERVER_ERROR` | 500 | везде | «Ошибка сервера, попробуйте позже» |
| — (форма B) | 400/404/405 | битый UUID, нет тела, нет роута | общий текст по HTTP-статусу |
| — (форма C) | 401/403 | фильтры Security | выход и `/login` |

---

## 3. Как всё должно работать

### 3.1. Сессия, хранение токена, выход

- **Хранилище:** `localStorage['podbor.admin.session'] = { accessToken, expiresAt, email }`. Почему не только память: при перезагрузке страницы админу пришлось бы снова вводить TOTP. Почему не `sessionStorage`: админ часто открывает отчёты в новых вкладках, а `sessionStorage` у каждой вкладки свой. Риск XSS такой же, как у любого JS-доступного хранилища. Компенсация: строгий CSP в nginx (`script-src 'self'`), никаких сторонних скриптов в админке, а токен проживёт максимум 24 часа. Когда появится httpOnly-cookie, хранение нужно пересмотреть (BE-11).
- **CSP админки** (S-9): nginx для `admin.site.by` отдаёт `Content-Security-Policy: frame-ancestors 'none'; script-src 'self'; …` — защита от clickjacking форм логина и настройки TOTP. Настраивается в nginx, подробности в `DEPLOYMENT.md`.
- **Синхронизация вкладок:** событие `storage` — выход в одной вкладке выходит во всех.
- **Истечение:** таймер до `expiresAt − 60 s`, баннер за 10 минут, затем автоматический выход. На 401 или 403 (форма C) на не-auth путях — выход сразу.
- **Черновики причин.** Текст в диалогах revise, delete и ban сохраняется в `sessionStorage` по ключу `draft:<action>:<id>`. Иначе причина, которую админ набирал, пока истекла сессия, потеряется при перелогине.
- **Выход:** кнопка в шапке → удалить сессию → `queryClient.clear()` → `/login`. Запроса на бэкенд нет (нет эндпоинта).
- **Пароль** живёт только в state формы и в state роутера при переходе `/login → /setup-totp`. В хранилища он не пишется никогда.

### 3.2. Guard'ы

- `RequireAuth` (обёртка над защищёнными роутами): нет сессии или `expiresAt` в прошлом → `<Navigate to="/login?returnTo=…">`. При первом рендере `GET /admin/me` через `useQuery(['me'])`. Пока запрос идёт — сплэш, при 401 — выход.
- `GuestOnly` (`/login`, `/setup-totp`): с живой сессией → редирект на `returnTo` или `/moderation`.
- `returnTo` принимается только как относительный путь внутри приложения (защита от open redirect).

### 3.3. Мутации: пессимистично, без оптимистичных апдейтов

Все действия админа необратимы и отправляют письма (подборщику, ожидающим покупателям). Поэтому **только пессимистичные обновления**: кнопка в состоянии loading и заблокирована до ответа, диалог не закрывается до `200`. Оптимистичный UI здесь вреден: при ошибке «откатить» уже показанное «одобрено» нельзя, а письмо либо ушло, либо нет.

После успеха:

| Мутация | Кеш |
|---|---|
| approve / revise / delete | `setQueryData(['queue'], убрать reportId)` + `invalidateQueries(['report', id])` + `invalidateQueries(['queue'])` (фоново). Навигация: следующий элемент очереди → `/reports/:nextId`, иначе `/moderation` с тостом |
| verify / ban | ответ — свежий `InspectorDto`: обновить элемент во всех `['inspectors', status?]`, затем invalidate. На вкладке `pending` верифицированный исчезает |
| pay | убрать батч из `['payouts','pending']`, invalidate `['payouts', *]` |

Конфликты 409 (`REPORT_NOT_PENDING_REVIEW`, `INSPECTOR_NOT_PENDING`, `PAYOUT_NOT_FOUND` и т.п.) означают, что состояние изменилось где-то ещё: в другой вкладке или после двойного клика. Реакция: тост с текстом из таблицы 2.7, закрыть диалог, перезапросить данные. Красной ошибкой это не показывать.

### 3.4. Подтверждения и обязательные причины

| Действие | Диалог | Обязательные поля | Валидация на фронте |
|---|---|---|---|
| Одобрить | простое подтверждение «Опубликовать отчёт? Подборщику и N ожидающим уйдёт уведомление» (N пока неизвестно, см. BE-2) | — | — |
| Вернуть на доработку | форма | `reasonText` | `trim`, не менее 10 символов, не более 2000. Бэкенд проверяет только `NotBlank`, а текст уходит подборщику дословно. Быстрые шаблоны причин вставляются в поле: «нет фото VIN», «размытые фото», «нет видео обхода» |
| Удалить отчёт | форма + ввод слова `УДАЛИТЬ` | `reasonText` | как у revise. Для `published` дополнительное предупреждение о покупателях (см. 2.4) |
| Верифицировать | простое подтверждение с ФИО и телефоном | — | — |
| Забанить | форма + отметка «Понимаю, что разбана нет» | `reason` | `trim`, не менее 10. Текст о фактических последствиях бана (С4) |
| Отметить оплаченным | подтверждение с ФИО, периодом и суммой крупно | — | — |

Кнопки показываются по состоянию:
- `approve` и `revise` — только при `status === 'pending_review'` и не удалён;
- `delete` — если не удалён;
- `verify` — только для `pending`; `ban` — для не-`banned`;
- `pay` — только для `pending`.

Бэкенд всё равно перепроверит условия, скрытие кнопок только для удобства.

### 3.5. Списки: пагинация, фильтры, сортировка

На бэкенде пагинации нет (2.1), поэтому всё делается **на клиенте**. Для MVP объёмы небольшие: очередь — десятки записей, подборщики — сотни.
- Таблицы — `Table` из shadcn (`packages/ui`) и небольшой хук `useClientTable(rows, { searchFields, sortBy, pageSize: 25 })`: поиск, сортировка по клику на заголовок, пагинация. Библиотеки таблиц нет (решение 1). На телефоне (< 768 px) таблица очереди превращается в список ячеек `Cell`; остальные таблицы просто прокручиваются по горизонтали.
- Состояние фильтров и вкладок хранится в URL (`?status=pending&q=иван&page=2`). Тогда ссылка воспроизводит вид, а «Назад» из карточки возвращает туда же.
- Поиск по подстроке на клиенте: подборщики — по ФИО, телефону, email; очередь — по VIN, марке, модели.
- Вкладки статуса у подборщиков и выплат передаются на бэкенд как `?status=` (фильтр есть). «Все» — без параметра.
- Когда появится серверная пагинация (BE-4), `useClientTable` заменяется запросом с `page`/`size`/`sort`, разметка таблицы не меняется. Контракт в BE-4.

### 3.6. Загрузка, пустые состояния, ошибки, актуальность

- Очередь: `refetchInterval: 60_000` + `refetchOnWindowFocus`. Счётчики в меню берутся из тех же запросов (`queue.length`, `inspectors?status=pending`, `payouts?status=pending`).
- Карточка отчёта: `staleTime` меньше TTL presigned URL (60 минут, `application.yml:31`), например 30 минут. Если `<img>` или `<video>` отдают `onError` (URL протух) — refetch карточки. Это актуально после BE-1.
- Пустые состояния:
  - очередь: «Очередь пуста — все отчёты разобраны»;
  - подборщики `pending`: «Новых заявок нет»;
  - выплаты `pending`: «Нет батчей к оплате». Плюс подсказка: батчи создаются автоматически 1-го числа.
- Ошибки загрузки: inline-блок с кнопкой «Повторить». 5xx и сеть — ретрай TanStack Query (2 раза). 4xx не ретраить.
- Карточка удалённого отчёта: баннер «Удалён <дата из history>, причина: …», кнопки действий скрыты.
- Error boundary на уровне layout: падение одного экрана не должно ронять навигацию.

### 3.7. API-клиент

`apps/admin/src/api/client.ts` — тонкая обёртка над `fetch`:
1. База `/api`, заголовок `Authorization`, если есть сессия.
2. Разбор ответа. `2xx` + пустое тело → `undefined`, иначе JSON. Не-`2xx` → `throw new ApiError({ status, errorCode?, detail?, fieldErrors?, raw })`. `errorCode` берётся из тела, если это JSON с таким полем (форма A/A'). Форма B — `errorCode` отсутствует. Форма C — тело игнорируется.
3. Глобальный обработчик 401/403 (кроме `/admin/auth/*`) — выход (3.1).
4. Типы DTO пишутся руками в `apps/admin/src/api/types.ts` по разделу 2, с учётом `uuid` у `PayoutBatch` и `reason`/`reasonText`. После springdoc они заменяются генерацией в `packages/api` (`PLAN_FRONTEND.md`, стек; фича ADM-17).
5. Моки на MSW (`msw`): хендлеры на все эндпоинты раздела 2 с фикстурами, включение через `VITE_API_MOCKS=1`. На моках воспроизводятся все ошибки из таблицы 2.7, включая форму C с пустым телом.

---

## 4. Чего не хватает на бэкенде

Порядок — по тому, насколько пробел мешает пользоваться админкой. BE-1 и BE-2 блокируют полноценную работу. Остальное — удобство и эксплуатация. **Сводный список всех бэкенд-доработок (покупатель, админка, Mini App) — в `BACKEND_TODO.md`.**

### BE-1. Presigned GET для медиа в модерации ✅
Без фото и видео модерировать отчёт нельзя: админ видел только `s3Key`.
**Реализовано:** в `GET /admin/reports/{id}` у каждого медиа есть `url` (presigned GET, TTL из `s3.presigned-url-ttl-minutes`, сейчас 60 минут). Переиспользован `purchase/dto/ReportMediaViewDto`, `s3Key` админу **не отдаётся** (решение: админу нужен только `url`).
```json
{ "id": "m-1", "kind": "PHOTO", "url": "https://s3.hoster.by/marketplace-media/reports/…?X-Amz-…", "status": "uploaded", "orderNo": 0 }
```
**Как сделано:** подпись ссылки вынесена в `MediaUrlService.generateViewUrl(s3Key)` (`shared/s3`). Маппер `ReportViewMapper` (`purchase/mapper`) строит `ReportViewDto` и вызывается из `ReportAccessServiceImpl` (покупатель) и `ModerationServiceImpl.getReportDetail` (админ). Протухание ссылок решает фронт: `onError` → refetch карточки (ADM-11). `<img>` и `<video>` с presigned URL не требуют CORS на бакете.

### BE-2. Контекст в карточке отчёта ❌
**Контракт:** расширить `AdminReportDetailDto`:
```json
{
  "status": "pending_review",
  "versionNo": 1,
  "inspectorId": "…",
  "report": { "...": "ReportViewDto: у медиа url, без s3Key (BE-1 ✅)" },
  "car": { "id": "…", "vin": "…", "make": "…", "model": "…", "year": 2017, "avbyListingUrl": "https://cars.av.by/…" },
  "inspector": { "id": "…", "fullName": "…", "phone": "…", "email": "…", "status": "verified" },
  "createdAt": "…",
  "submittedAt": "…",
  "deletedAt": null,
  "waitingBuyersCount": 3,
  "paidPurchasesCount": 0,
  "history": [ { "adminId": "…", "adminEmail": "admin@example.com", "action": "revise", "reason": "…", "createdAt": "…" } ]
}
```
`car` — существующий `car/dto/CarDto`. `waitingBuyersCount` — `count(report_requests where car_id)`, нужен для текста подтверждения approve. `paidPurchasesCount` нужен для предупреждения при удалении.

### BE-3. Очередь: реальная дата отправки и подборщик ❌
**Контракт:** в `ModerationQueueItemDto` добавить `inspectorName`, `inspectorStatus`, `priceByn`, `resubmitted: boolean` (есть `revise` в журнале) и настоящий `submittedAt`. Для последнего нужна миграция `reports.submitted_at TIMESTAMPTZ`, которую проставляет `submitForModeration`. Сортировать по `submitted_at ASC`, тогда повторно отправленный отчёт встаёт в конец очереди, а не на старую позицию. Альтернатива без миграции: писать в `moderation_log` запись `action='submit'`, но `admin_id NOT NULL` это не пустит.

### BE-4. Пагинация и фильтры (общий контракт) ❌
Для MVP не блокирует (3.5). Нужна для реестра отчётов и покупок, которые растут без ограничений.
```
GET /admin/<resource>?page=0&size=25&sort=createdAt,desc&status=…&q=…
→ { "items": [ … ], "page": 0, "size": 25, "total": 137 }
```
Одна DTO `PageDto<T>(List<T> items, int page, int size, long total)`. В jOOQ — `.limit().offset()` + `selectCount()`. Неизвестный `status` → `400 BAD_REQUEST`, а не молчаливый `[]`.

### BE-5. Реестр всех отчётов ❌
Сейчас админ видит только очередь. Опубликованный, удалённый или висящий на доработке отчёт можно открыть только по UUID.
```
GET /admin/reports?status=published|pending_review|revision_required|draft&deleted=false|true|any&inspectorId=&carId=&q=<vin|марка>&page=&size=
→ PageDto<{ reportId, status, deletedAt, carId, vin, make, model, year, inspectorId, inspectorName, priceByn, createdAt, submittedAt, paidPurchasesCount }>
```
Осторожно с маршрутом: `GET /admin/reports/queue` и `GET /admin/reports/{id}` уже есть. `GET /admin/reports` (без сегмента) с ними не конфликтует.

### BE-6. Дашборд со счётчиками ❌
```
GET /admin/stats
→ { "pendingReview": 4, "revisionRequired": 2, "inspectorsPending": 1, "payoutBatchesPending": 3,
    "payoutBatchesPendingAmountByn": 72000, "unbatchedPayoutsAmountByn": 18000,
    "purchasesPaidLast30d": 12, "revenueLast30dByn": 60000, "purchasesStuckPending": 1 }
```
Пока эндпоинта нет, счётчики в меню считаются из списков (3.6).

### BE-7. Покупки, платежи, отзыв ссылки ❌
Без этого админ не может ответить покупателю «я заплатил, где отчёт?». Особенно актуально, пока ссылка уходит только на email и не доходит тем, кто вошёл по телефону (`PLAN_FINAL_CHECKLIST.md` 2.3).
```
GET  /admin/purchases?status=pending|paid|failed&reportId=&buyer=<email|телефон>&page=&size=
     → PageDto<{ id, reportId, carTitle, buyerId, buyerEmail, buyerPhone, amountByn, status,
                 bepaidCheckoutToken, createdAt, paidAt, accessTokenExpiresAt, accessRevokedAt }>
GET  /admin/purchases/{id}                → то же + payout { id, amountByn, payoutBatchId }
POST /admin/purchases/{id}/revoke-access  body { "reason": "…" } → 200 { accessRevokedAt }
     ставит report_access_tokens.revoked_at = now() для всех токенов покупки
     (колонка есть с V009, проверка уже есть в ReportAccessServiceImpl.java:57;
      см. PLAN_REPORT_VIEW.md, решение 6)
POST /admin/purchases/{id}/reissue-access → 200, новый токен + повторная отправка ссылки
```
Ошибки: `404 PURCHASE_NOT_FOUND` (код уже есть), новый `409 PURCHASE_NOT_PAID` для revoke и reissue у неоплаченной покупки.

### BE-8. Ручной запуск батчей и reconcile + включение расписания ❌
`@EnableScheduling` уже включён (`Application.java:15`), расписание работает. Ручные триггеры всё равно нужны: не ждать 1-го числа и 15 минут reconcile, видеть состав батча:
```
POST /admin/payouts/run-batches   → 200 { "batchesCreated": 3, "totalAmountByn": 72000 }
POST /admin/purchases/reconcile   → 200 { "checked": 5, "markedPaid": 1, "markedFailed": 2 }
GET  /admin/payouts/unbatched     → [{ inspectorId, inspectorName, count, amountByn }]  // накоплено, но ещё не в батче
GET  /admin/payouts/{id}          → PayoutBatch + items [{ purchaseId, reportId, amountByn, createdAt }]
```
`run-batches` нужно защитить от параллельного запуска (`pg_try_advisory_lock`, см. `PLAN_FINAL_CHECKLIST.md` 3.8). Сейчас повторный запуск безопасен, потому что берёт только начисления без батча, но гонка двух вызовов создаст дубли.

### BE-9. Подборщики: история, разбан, сортировка ❌
- В `InspectorDto` добавить `createdAt`, `bannedAt`, `banReason`, `reportsCount`, `publishedReportsCount`. Сортировка `created_at DESC`. Миграция `inspectors.banned_at`, `inspectors.ban_reason`.
- `POST /admin/inspectors/{id}/unban` `{ "reason": "…" }` → `InspectorDto`, переход `banned → verified`, ошибка `409 INSPECTOR_NOT_BANNED`.
- `POST /admin/inspectors/{id}/reject` `{ "reason": "…" }` — отклонить заявку `pending` без бана (опционально, новый статус `rejected`).
- `GET /admin/inspectors/{id}` — карточка с отчётами и начислениями.
- Решить, что бан делает с опубликованными отчётами и начислениями (гоча 7).

### BE-10. Выплаты: ошибки и реквизиты ❌
- Разделить `PAYOUT_NOT_FOUND` (404) и новый `PAYOUT_ALREADY_PAID` (409). Сейчас оба случая дают 404 (`PayoutServiceImpl.java:46-48`).
- Сохранять `paid_by_admin_id` и опционально `payment_reference` (номер платёжки): `POST .../pay { "reference": "ПП №123" }`.
- **Реквизиты подборщика** (IBAN или карта, получатель) нигде не хранятся: ни в `inspectors`, ни в регистрации Mini App. Без них админ платит «по памяти». Нужна миграция и поле в регистрации или профиле подборщика. Админке нужны они в `PayoutBatch`.

### BE-11. Авторизация админа ❌
- **Двухшаговая настройка TOTP**: `setup-totp` кладёт секрет в `totp_pending_secret`, новый `POST /admin/auth/confirm-totp { email, password, totpCode }` переносит его в `totp_secret` и сразу возвращает `AdminAuthResponse`. Повторный `setup-totp` при неподтверждённом секрете перевыпускает его, а не отвечает 409. Это снимает риск потерять доступ из С1.
- **JSON-тело для 401 и 403**: entry point и access denied handler пишут `ProblemDetail` с `errorCode` `UNAUTHORIZED` или `FORBIDDEN`. Оба кода уже есть в `ErrorCode.java:57-66` и нигде не используются. Тогда форма C станет формой A.
- `GET /admin/me` вместо `GET /admin/` (слэш легко потерять). Старый путь `GET /admin/` удалён полностью, алиаса нет (приложение ещё не в работе, вызывать его некому).
- **Rate limit на `/admin/auth/**`** (5 попыток в минуту по IP и email) и защита от повторного использования TOTP-кода. ⚠️ Приоритет повышен (решение 3): защиты на nginx нет, это единственный барьер против перебора.
- Опционально: сократить TTL до 8–12 часов и сделать refresh для админа в httpOnly-cookie. Либо добавить `jti` + таблицу отзыва для настоящего logout.

### BE-12a. CORS ⚪ (не нужен при текущих решениях)
Админке CORS **не нужен**, если и в dev (Vite proxy), и в prod (nginx `/api`) запросы идут с того же origin. Если админку когда-нибудь раздадут с отдельного домена (`admin.site.by` → `api.site.by`), понадобится `http.cors(...)` в `adminChain` **и** `defaultChain`. Причина: ответ на error-dispatch `/error` для 401 проходит через `defaultChain`, и без CORS-заголовков браузер покажет вместо 401 сетевую ошибку. Общий пункт — `PLAN_FRONTEND.md`, предусловие 1.

### BE-12b. springdoc 🟡 (делается первым бэкенд-пунктом, R-1)
Нужен для генерации типов (ADM-17). По итогам ревью (`REVIEW_REPORT.md`, R-1) это теперь **первый** пункт бэкенда — раньше фронтовых фич, см. `BACKEND_TODO.md` (B-80). `/v3/api-docs` нужно открыть в `defaultChain`. Админские эндпоинты попадут в спецификацию автоматически. Имеет смысл сделать отдельную группу `admin` (`GroupedOpenApi`, `pathsToMatch("/admin/**")`) и описать Bearer-схему.

### BE-13. Целостность при удалении отчёта и бане ❌
Решение 4: удаление = **снятие с продажи**.
- `initiatePurchase` должен отказывать удалённому отчёту: добавить `.and(REPORTS.DELETED_AT.isNull())` в `requirePublishedReport` (`PurchaseServiceImpl.java:214-220`).
- `getReportByToken` перестаёт проверять `reports.deleted_at` (`ReportAccessServiceImpl.java:56-61`): оплаченный токен продолжает работать. То же в `GET /purchases/{id}/view` (G-6 покупателя).
- Уведомлять купивших не нужно, возврата нет.

### BE-14. Мелочи в данных ❌
- `ORDER BY order_no` для `report_section_item` (`ReportServiceImpl.java:225-228`) и `report_media`. `confirmUpload` должен выставлять `order_no`.
- Уведомление о батче содержит английское название месяца: `periodStart.getMonth()` → `"AUGUST"` (`PayoutBatchScheduler.java:70`). Админки не касается, но письмо увидит подборщик.

---

## 5. Гочи, найденные при разборе кода

1. ~~**Расписание выключено.**~~ Исправлено: `@EnableScheduling` включён (`Application.java:15`). Для локальной проверки ADM-10 батчи всё равно появятся только 1-го числа — до BE-8 используйте моки или вставки в `payout_batches` руками.
2. **`PayoutBatch.uuid` вместо `id`** (`purchase/dto/PayoutBatch.java:7`). Легко написать `batch.id` и получить `POST /admin/payouts/undefined/pay` → 400 форма B.
3. ~~`GET /admin/` работает только со слэшем~~ — исправлено в B-16: путь теперь `GET /admin/me` (`auth/controller/AdminController.java:22`).
4. **Первый вход с пустым TOTP-полем невозможен.** `totpCode @NotBlank` проверяется раньше пароля (`AdminLoginRequest.java:8`), поэтому `ADMIN_TOTP_NOT_CONFIGURED` можно получить, только отправив какой-то код. Секрет при `setup-totp` сохраняется до подтверждения (`AdminAuthServiceImpl.java:68-69`): закрыл вкладку — остался без доступа.
5. **`submittedAt` в очереди — это `created_at`** (`ModerationServiceImpl.java:36,45`). Отчёт, вернувшийся после доработки, стоит в очереди по дате создания черновика.
6. **Удалённый отчёт неотличим от живого** в `AdminReportDetailDto`, признак можно вывести только из `history`. При этом удалённый `published`-отчёт **по-прежнему можно купить** (`PurchaseServiceImpl.java:184-197`), а у уже купивших ссылка перестаёт работать.
7. **Бан почти ни на что не влияет**, а верификация не влияет ни на что. Бан блокирует только `POST /inspector/reports`. `pending`-подборщик работает как `verified` (`PLAN_FINAL_CHECKLIST.md` 3.2). Причина бана нигде не хранится.
8. **Три формы ошибок** (2.2). `401`/`403` из фильтров приходят без `errorCode`, а `401` логина — с ним. Невалидный UUID, битое тело и неизвестный роут дают `ProblemDetail` без `errorCode`.
9. **`approve`, `revise`, `delete` и `pay` отвечают `200` с пустым телом**, а `verify` и `ban` — `200` с DTO. Для одной и той же категории действий ответы разные.
10. **`reason` у бана и `reasonText` у отчётов** — разные имена полей для одинакового смысла.
11. **`PAYOUT_NOT_FOUND` = «уже оплачен».** 404 на повторное нажатие — это нормальный конфликт, а не ошибка.
12. **Порядок пунктов секции не гарантирован** (нет `ORDER BY`), `orderNo` медиа всегда `0`. `ReportView` сортирует медиа по `orderNo`, но при равных значениях порядок остаётся случайным.
13. **Админский JWT принимается и `defaultChain`** (там только `authenticated()`), например на `/purchases` с `adminId` в роли `buyerId`. Фронту это не мешает, но админке не стоит ходить в покупательские эндпоинты своим токеном.

---

## 6. Разбивка на фичи

Каждая фича рассчитана на 0,5–1 день. Первыми идут фичи, для которых бэкенд готов (ADM-1…ADM-10). Затем фичи с бэкенд-предусловиями (ADM-11…ADM-17), их можно начинать на моках параллельно с бэкендом.

Общее для всех фич: TypeScript strict (`frontend/tsconfig.base.json`), `npm run typecheck` зелёный, строки интерфейса на русском.

### ADM-1. Каркас `apps/admin` — 0,5 дня
**Цель:** пустое приложение запускается и собирается в том же монорепозитории.
**Состав:** `apps/admin/` по образцу `apps/web`: `package.json` (`@podbor/admin`), `vite.config.ts` (порт 5174, прокси `/api` → 8080 с rewrite), `tsconfig.json`, `index.html`, `src/main.tsx` (`QueryClientProvider`, роутер, `<Toaster />`), `src/index.css` (`tailwindcss`, `@podbor/ui/theme.css`, `@source` на `packages/ui/src`, шрифт Onest). В `packages/ui` добавить shadcn-компоненты `Dialog`, `Tabs`, `Textarea`, `Table`, `DropdownMenu`. Зависимости: `@podbor/ui`, `react-router`, `@tanstack/react-query`, `lucide-react`, `react-hook-form`, `zod`, `@hookform/resolvers`, `qrcode.react`, dev: `msw`. MUI не ставится. Скрипт `dev:admin` в корневом `package.json`.
**Эндпоинты:** нет.
**Зависимости:** DS-1 (`PLAN_FRONTEND_DESIGN.md`, раздел 8).
**Приёмка:**
- [ ] `npm run dev:admin` открывает страницу на `localhost:5174`
- [ ] `npm run build` и `npm run typecheck` проходят для всех workspaces
- [ ] `ReportView` из `@podbor/ui` рендерится на тестовой странице с моком из `apps/web/src/mocks/report.ts`, стили Tailwind и токены применяются
- [ ] `GET /api/admin/auth/login` через прокси доходит до бэкенда (405, а не ошибка прокси)

**Моки:** не нужны.

### ADM-2. API-клиент, ошибки, типы, моки — 1 день
**Цель:** единая точка работы с API, которая корректно разбирает все формы ошибок (2.2).
**Состав:** `src/api/client.ts` (`apiFetch`, `ApiError`), `src/api/types.ts` (все DTO раздела 2), `src/api/errorMessages.ts` (таблица 2.7), `src/api/endpoints/*.ts` (функции на каждый эндпоинт), `src/mocks/handlers.ts` + фикстуры (очередь из 5 отчётов, детальный отчёт с историей, подборщики во всех статусах, батчи `pending`/`paid`), включение по `VITE_API_MOCKS=1`. Хук `onUnauthorized` пока заглушка, его подключит ADM-3.
**Эндпоинты:** все из раздела 2 (только обёртки).
**Зависимости:** ADM-1.
**Приёмка:**
- [ ] `200` с пустым телом → `undefined` без исключения
- [ ] форма A → `ApiError` с `errorCode`, `status`, `detail`
- [ ] форма A' → `fieldErrors: Record<string, string>` из `errors: ["поле: текст"]`
- [ ] форма B (невалидный UUID) → `ApiError` без `errorCode`, текст по статусу
- [ ] форма C (401 с пустым телом и с JSON Boot) → вызывается `onUnauthorized`, но **не** для `/admin/auth/*`
- [ ] сетевая ошибка → `ApiError` со `status: 0`
- [ ] `PayoutBatch` типизирован с полем `uuid`
- [ ] в режиме моков все эндпоинты отвечают, ошибки из 2.7 можно вызвать через флаг в фикстуре

**Моки:** это фича моков.

### ADM-3. Логин и сессия — 1 день
**Цель:** админ с настроенным TOTP входит, сессия переживает перезагрузку и корректно заканчивается.
**Экраны и компоненты:** `/login` (email, пароль, 6-значный код, `inputMode="numeric"`, автоотправка по 6-й цифре), `SessionProvider` (localStorage, `expiresAt`, событие `storage`, таймер), `RequireAuth`, `GuestOnly`, обработка `returnTo`, баннер «сессия скоро истечёт».
**Эндпоинты:** `POST /admin/auth/login`, `GET /admin/me`.
**Зависимости:** ADM-2.
**Приёмка:**
- [ ] верные данные → переход на `returnTo` или `/moderation`, токен и `expiresAt` в localStorage
- [ ] `ADMIN_INVALID_CREDENTIALS` → ошибка под формой, пароль и код очищены
- [ ] `ADMIN_TOTP_INVALID` → ошибка у поля кода, очищен только код
- [ ] `ADMIN_TOTP_NOT_CONFIGURED` → переход на `/setup-totp`, email и пароль переданы через state роутера (не в URL и не в storage)
- [ ] пустое поле → валидация на фронте, запрос не уходит
- [ ] перезагрузка страницы с живым токеном → остаёмся внутри, `GET /admin/me` вызывается один раз
- [ ] 401 на любом защищённом запросе → `/login?returnTo=…` с сообщением «Сессия истекла»
- [ ] истечение `expiresAt` без запросов → автоматический выход; баннер появляется за 10 минут
- [ ] выход в одной вкладке → выход во всех
- [ ] `returnTo=https://evil.com` игнорируется

**Моки:** полностью, в том числе короткий `expiresIn` для проверки таймера.

### ADM-4. Первый вход: настройка TOTP — 0,5 дня
**Цель:** админ без TOTP сам настраивает 2FA и входит.
**Экраны и компоненты:** `/setup-totp`. Шаг 1 — email и пароль, если не пришли из `/login`. Шаг 2 — QR (`qrcode.react` по `otpAuthUrl`), `secret` с копированием, предупреждение «показывается один раз», поле кода. Шаг 3 — `login` с кодом, затем `/moderation`. Ссылка «Первый вход» на `/login`.
**Эндпоинты:** `POST /admin/auth/setup-totp`, `POST /admin/auth/login`.
**Зависимости:** ADM-3.
**Приёмка:**
- [ ] QR сканируется Google Authenticator и 1Password, код из приложения проходит `login`
- [ ] `ADMIN_TOTP_ALREADY_CONFIGURED` → сообщение и ссылка обратно на `/login`
- [ ] `ADMIN_INVALID_CREDENTIALS` → ошибка на шаге 1
- [ ] неверный код на шаге 2 → можно повторить ввод, QR остаётся на экране, повторный `setup-totp` не вызывается
- [ ] попытка уйти со страницы на шаге 2 (`beforeunload` и уход по роутеру) → предупреждение
- [ ] пароль нигде не сохраняется, после успеха state очищается

**Моки:** полностью.

### ADM-5. Layout и навигация — 0,5 дня
**Цель:** каркас защищённой части.
**Экраны и компоненты:** `AppShell` (левое меню, шапка с email админа из `GET /admin/me` и кнопкой «Выйти»), пункты меню со счётчиками, простое условие в коде вместо инфраструктуры feature-флагов (`reports`, `purchases`, `dashboard` скрыты, пока не готов соответствующий бэкенд, — обычный `if`/константа, мелкое сокращение по ревью), `/` → `/moderation`, страница 404, error boundary на контент-области, заголовок вкладки по экрану.
**Эндпоинты:** `GET /admin/me`, для счётчиков `GET /admin/reports/queue`, `GET /admin/inspectors?status=pending`, `GET /admin/payouts?status=pending`.
**Зависимости:** ADM-3.
**Приёмка:**
- [ ] все защищённые роуты внутри `AppShell`, `/login` и `/setup-totp` — вне его
- [ ] счётчики обновляются после мутаций (инвалидация) и раз в минуту
- [ ] «Выйти» очищает сессию и кеш запросов
- [ ] исключение в экране не ломает меню, показывается «Что-то пошло не так» и кнопка «Обновить»
- [ ] неизвестный путь → 404 внутри layout

**Моки:** полностью.

### ADM-6. Очередь модерации — 0,5–1 день
**Цель:** админ видит, что ждёт модерации, и открывает отчёт.
**Экраны и компоненты:** `/moderation`, таблица (`Table` + `useClientTable`; на телефоне — список `Cell`): машина (`make model year`, при `null` — «Без названия»), VIN (моноширинный, копируется), подборщик (пока `inspectorId`, сокращённый до 8 символов; имя подтягивается из кеша `['inspectors']`, если он загружен), «в очереди с» (относительное время, с подписью «по дате создания», гоча 5). Клиентский поиск по VIN, марке, модели. Параметры в URL, клик по строке → `/reports/:id`, пустое состояние, `refetchInterval` 60 с.
**Эндпоинты:** `GET /admin/reports/queue`.
**Зависимости:** ADM-5.
**Приёмка:**
- [ ] порядок как у бэкенда (старые сверху), сортировка по колонкам на клиенте
- [ ] поиск фильтрует без запроса к бэкенду, значение хранится в `?q=`
- [ ] пустая очередь → пустое состояние
- [ ] ошибка загрузки → блок «Повторить»
- [ ] возврат из карточки кнопкой «Назад» восстанавливает поиск и страницу

**Моки:** полностью.

### ADM-7. Карточка отчёта (просмотр) — 1 день
**Цель:** админ видит весь отчёт и историю модерации.
**Экраны и компоненты:** `/reports/:id`, две колонки. Слева `ReportView` через адаптер `toReportViewData` (медиа — по `url` из ответа (BE-1 ✅), плейсхолдер только при `url == null`), `showPrice`. Справа: статус-чип (`draft`, `pending_review`, `revision_required`, `published`, «удалён»), цена (`formatPrice`), `carId`, `inspectorId` со ссылкой на `/inspectors?q=…`, статус подборщика из кеша с предупреждением «не верифицирован», таймлайн `history` (действие по-русски, причина, дата). Баннер «повторная отправка после доработки» (статус `pending_review` + последняя запись `revise`). Баннер «удалён» (есть запись `delete`). Шапка `ReportHeader` из строки очереди в кеше, если есть.
**Эндпоинты:** `GET /admin/reports/{id}`.
**Зависимости:** ADM-6. Бэкенд: BE-1 ✅ готов; без BE-2 карточка работает с оговорками.
**Приёмка:**
- [ ] отчёт в любом статусе и удалённый открываются по прямой ссылке
- [ ] `REPORT_NOT_FOUND` и невалидный UUID → экран «Отчёт не найден» со ссылкой на очередь
- [ ] секции идут по `orderNo`, пункты внутри секции — стабильно (сортировка по `itemKey`, пока бэкенд не отдаёт порядок)
- [ ] у медиа видны плейсхолдеры с типом (фото или видео) и статусом; `VIDEO` в `pending` отмечено «не обработано»
- [ ] история отображается от новых к старым, `approve` без причины
- [ ] адаптер покрыт юнит-тестом (vitest) на фикстуре из раздела 2.4

**Моки:** полностью.

### ADM-8. Действия модерации — 1 день
**Цель:** одобрить, вернуть или удалить отчёт безопасно и без двойных действий.
**Экраны и компоненты:** панель действий в `/reports/:id`: `ApproveDialog`, `ReviseDialog` (причина, шаблоны, счётчик символов, черновик в sessionStorage), `DeleteDialog` (причина + ввод «УДАЛИТЬ», предупреждение для `published`). Видимость кнопок по 3.4, пессимистичные мутации и кеш по 3.3, переход к следующему в очереди. Горячие клавиши (`A` — одобрить, `R` — доработка) — **⏭ второй этап** (мелкое сокращение по ревью).
**Эндпоинты:** `POST /admin/reports/{id}/approve`, `/revise`, `/delete`.
**Зависимости:** ADM-7.
**Приёмка:**
- [ ] approve: после 200 отчёт пропадает из очереди, открывается следующий, тост «Опубликовано»
- [ ] revise с пустой или короткой причиной → кнопка неактивна; с причиной → 200, отчёт уходит из очереди
- [ ] delete без слова «УДАЛИТЬ» не отправляется; после 200 карточка показывает баннер «удалён», кнопки скрыты
- [ ] двойной клик не отправляет второй запрос
- [ ] `409 REPORT_NOT_PENDING_REVIEW` или `REPORT_ALREADY_DELETED` → тост, диалог закрыт, карточка и очередь перезагружены
- [ ] `400 BAD_REQUEST` → ошибка у поля причины
- [ ] черновик причины переживает истечение сессии и повторный вход
- [ ] для `published`, `revision_required` и `draft` видна только кнопка «Удалить»

**Моки:** полностью, включая 409.

### ADM-9. Подборщики — 1 день
**Цель:** верифицировать новых, банить недобросовестных.
**Экраны и компоненты:** `/inspectors`, вкладки «Ожидают» (`pending`, по умолчанию, со счётчиком), «Верифицированы», «Забанены», «Все» → `?status=`. Таблица: ФИО, телефон (`tel:`), email (`mailto:`), Telegram ID (ссылка `tg://user?id=`), статус. Клиентский поиск `?q=`, клиентская сортировка по ФИО (бэкенд порядок не гарантирует). `VerifyDialog`, `BanDialog` (причина, чекбокс «разбана нет», текст о фактических последствиях из С4).
**Эндпоинты:** `GET /admin/inspectors?status=`, `POST /admin/inspectors/{id}/verify`, `POST /admin/inspectors/{id}/ban`.
**Зависимости:** ADM-5.
**Приёмка:**
- [ ] вкладки переключают `?status=`, «Все» — без параметра
- [ ] verify → строка уходит из «Ожидают», в кеше обновлён DTO из ответа, счётчик в меню уменьшился
- [ ] ban → статус `banned`, тело запроса `{ reason }` (не `reasonText`)
- [ ] кнопка «Верифицировать» только у `pending`, «Забанить» — у всех, кроме `banned`
- [ ] `409 INSPECTOR_NOT_PENDING` / `INSPECTOR_ALREADY_BANNED` → тост и обновление списка
- [ ] пустые вкладки → пустые состояния

**Моки:** полностью.

### ADM-10. Выплаты — 1 день
**Цель:** видеть, кому сколько платить, и отмечать оплату.
**Экраны и компоненты:** `/payouts`, вкладки «К оплате» (`pending`, по умолчанию), «Оплачено» (`paid`), «Все». Таблица: подборщик (имя + email), период (только даты: «август 2026» по `periodStart`), сумма (`formatByn`), создан, оплачен. Итог суммы по вкладке и по фильтру. `PayDialog` (ФИО, период, сумма крупно, «Отметить оплаченным» необратимо). Пустое состояние с подсказкой про 1-е число. Экспорт текущей вкладки в CSV (клиентский) для бухгалтерии — **⏭ второй этап** (мелкое сокращение по ревью).
**Эндпоинты:** `GET /admin/payouts?status=`, `POST /admin/payouts/{uuid}/pay`.
**Зависимости:** ADM-5. Бэкенд: готов. Для локальной проверки до 1-го числа нужны вставки в `payout_batches` руками или BE-8.
**Приёмка:**
- [ ] в URL запроса `pay` подставляется `batch.uuid`
- [ ] после 200 батч уходит из «К оплате», появляется в «Оплачено» с `paidAt`
- [ ] `404 PAYOUT_NOT_FOUND` → тост «Батч уже оплачен или не найден», список обновлён
- [ ] сумма показывается в BYN из копеек, итог по вкладке совпадает с суммой строк
- [ ] CSV открывается в Excel без проблем с кодировкой (UTF-8 BOM, разделитель `;`) — ⏭ второй этап, не блокирует приёмку остального

**Моки:** полностью (на моках и проверяется основная часть).

### ADM-11. Медиа в модерации — 0,5 дня
**Цель:** настоящие фото и видео в карточке отчёта.
**Состав:** в адаптере `url` берётся прямо из `report` (BE-1 ✅), плейсхолдер остаётся только при `url == null`. Обработка `onError` у `<img>`/`<video>` → refetch карточки (URL протух). `staleTime` карточки 30 мин. Кнопка «Открыть оригинал» в новой вкладке.
**Эндпоинты:** `GET /admin/reports/{id}` с `url` у медиа.
**Зависимости:** ADM-7. Бэкенд: BE-1 ✅ готов.
**Приёмка:**
- [ ] фото открываются в лайтбоксе `ReportView`, видео проигрывается
- [ ] через 60+ минут на открытой карточке медиа перезагружаются без ручного обновления
- [ ] отчёт без медиа и с `VIDEO` в `pending` отображаются корректно

**Моки:** да, `url` в фикстурах — data-URI или файлы из `public/`.

### ADM-12. Контекст машины и подборщика в очереди и карточке — 0,5 дня
**Цель:** решение по отчёту без поиска данных по UUID.
**Состав:** в очереди колонки «Подборщик» (имя и статус), «Цена», «Повторно»; сортировка по реальному `submittedAt`. В карточке шапка `ReportHeader` из `car` и `inspector`, ссылка на av.by, `deletedAt`, email админа в истории, текст approve «уведомим N ожидающих», предупреждение при удалении «N покупателей потеряют доступ».
**Эндпоинты:** расширенные `GET /admin/reports/queue`, `GET /admin/reports/{id}`.
**Зависимости:** ADM-6, ADM-8. **Бэкенд: BE-2, BE-3.**
**Приёмка:**
- [ ] обходные пути (кеш очереди, `history` для признака удаления) удалены из кода
- [ ] повторно отправленный отчёт помечен в очереди и отсортирован по дате отправки
- [ ] у неверифицированного подборщика предупреждение видно прямо в очереди

**Моки:** да, по контрактам BE-2 и BE-3.

### ADM-13. Реестр отчётов — 1 день
**Цель:** найти любой отчёт: опубликованный, на доработке, удалённый.
**Экраны и компоненты:** `/reports`: простой массив с фильтрами на клиенте (статус, удалённые, подборщик, поиск по VIN или марке) — как у подборщиков, `useClientTable` (3.5). Серверная пагинация — **⏭ второй этап** (R-5: реестр проще сделать без неё, как у подборщиков). Параметры в URL, клик → `/reports/:id`. Из карточки подборщика и карточки покупки — переход с предустановленным фильтром.
**Эндпоинты:** `GET /admin/reports?status=&deleted=&inspectorId=&carId=&q=`.
**Зависимости:** ADM-7. **Бэкенд: BE-5** (без BE-4).
**Приёмка:**
- [ ] фильтры работают на клиенте без повторного запроса
- [ ] неизвестный статус в URL → фильтр сброшен, а не пустой список
- [ ] пункт меню «Отчёты» включён флагом

**Моки:** да, на фикстуре из 100 отчётов (без постраничной отдачи).

### ADM-14. Дашборд — 0,5 дня — ⏭ второй этап (R-4)
**Цель:** стартовый экран «что требует внимания». Отложено на MVP вместе с бэкендом (**BE-6** — тоже второй этап): счётчики в меню и так считаются из списков (3.6), отдельный `/admin/stats` не обязателен.
**Экраны и компоненты:** `/` — карточки-счётчики со ссылками: на модерации, на доработке, заявки подборщиков, батчи к оплате (количество и сумма), накоплено вне батчей, покупки за 30 дней, выручка, зависшие `pending`-платежи. Счётчики в меню переходят на `GET /admin/stats`.
**Эндпоинты:** `GET /admin/stats`.
**Зависимости:** ADM-5. **Бэкенд: BE-6.**
**Приёмка:**
- [ ] каждая карточка ведёт на отфильтрованный список
- [ ] обновление раз в минуту и после мутаций
- [ ] `/` показывает дашборд вместо редиректа

**Моки:** да.

### ADM-15. Покупки и отзыв ссылки — 1 день
**Цель:** отвечать на обращения покупателей.
**Экраны и компоненты:** `/purchases`: фильтр по статусу, поиск по email или телефону на клиенте, без серверной пагинации (как ADM-13, R-5). Карточка покупки (drawer) — **только просмотр**: отчёт, покупатель, сумма, статус, токен bePaid, срок и статус ссылки, начисление подборщику. Действие «Отозвать ссылку» (причина, подтверждение) остаётся. «Выпустить новую ссылку» — **⏭ второй этап** (R-3: после B-32 и B-38 покупатель получает доступ из «Моих покупок», перевыпуск для MVP не обязателен).
**Эндпоинты:** `GET /admin/purchases`, `GET /admin/purchases/{id}`, `POST .../revoke-access`.
**Зависимости:** ADM-5. **Бэкенд: BE-7** (без BE-4).
**Приёмка:**
- [ ] покупка находится по email покупателя
- [ ] revoke → в карточке «ссылка отозвана <дата>», повторный revoke недоступен
- [ ] `PURCHASE_NOT_FOUND` и `PURCHASE_NOT_PAID` обработаны
- [ ] пункт меню «Покупки» включён флагом

**Моки:** да.

### ADM-16. Ручной запуск батчей и reconcile, детали батча — 0,5 дня
**Цель:** не зависеть от cron, видеть состав выплаты.
**Состав:** на `/payouts` — блок «Накоплено вне батчей» (по подборщикам) и кнопка «Сформировать батчи сейчас» (подтверждение, результат в тосте). Раскрытие строки батча — список покупок в нём. На `/purchases` — кнопка «Сверить зависшие платежи с bePaid».
**Эндпоинты:** `POST /admin/payouts/run-batches`, `GET /admin/payouts/unbatched`, `GET /admin/payouts/{id}`, `POST /admin/purchases/reconcile`.
**Зависимости:** ADM-10 (и ADM-15 для reconcile). **Бэкенд: BE-8.**
**Приёмка:**
- [ ] после «Сформировать» новые батчи появляются во вкладке «К оплате», блок «Накоплено» пустеет
- [ ] повторное нажатие во время выполнения заблокировано
- [ ] сумма позиций батча совпадает с `amountByn`

**Моки:** да.

### ADM-17. Типы из OpenAPI — 0,5 дня
**Цель:** фронт перестаёт компилироваться при изменении DTO на бэкенде, а не падает в рантайме.
**Состав:** генерация `packages/api` (`openapi-typescript` + `openapi-fetch`, `PLAN_FRONTEND.md`, стек) по группе `admin`. `src/api/types.ts` заменяется реэкспортом сгенерированных типов, `client.ts` поверх `openapi-fetch` сохраняет обработку ошибок из ADM-2.
**Зависимости:** ADM-2. **Бэкенд: springdoc (BE-12b).** Если BE-12b сделан до ADM-2 — ADM-17 не нужна, типы генерируются сразу (R-1).
**Приёмка:**
- [ ] `npm run gen:api` генерирует типы из `http://localhost:8080/v3/api-docs/admin`
- [ ] ручных дублей DTO в `apps/admin` не осталось
- [ ] переименование поля в Java-DTO ломает `typecheck` админки

**Моки:** MSW-хендлеры типизируются сгенерированными путями.

### Сводка зависимостей

```
ADM-1 → ADM-2 → ADM-3 → ADM-4
                  └──→ ADM-5 ─┬→ ADM-6 → ADM-7 → ADM-8
                              ├→ ADM-9
                              └→ ADM-10
BE-1  ────────────────→ ADM-11 (← ADM-7)
BE-2, BE-3 ───────────→ ADM-12 (← ADM-6, ADM-8)
BE-5 ─────────────────→ ADM-13 (без BE-4 — без серверной пагинации, R-5)
BE-6 ─────────────────→ ADM-14 — ⏭ второй этап (R-4)
BE-7 ─────────────────→ ADM-15 (без BE-4, R-5; перевыпуск ссылки — ⏭ второй этап, R-3)
BE-8 ─────────────────→ ADM-16 (← ADM-10, ADM-15)
BE-12b (springdoc) ───→ ADM-17 (← ADM-2)
```

**Минимально полезная админка** — ADM-1…ADM-10 (≈ 7–8 дней) + BE-1 → ADM-11. Без медиа модерировать отчёты по-настоящему нельзя. Всё остальное относится к эксплуатации и удобству; ADM-14 (дашборд) и перевыпуск ссылки в ADM-15 — **⏭ второй этап** (R-3, R-4), ADM-13 и ADM-15 на MVP обходятся без серверной пагинации (R-5). Бэкенд-пункты пишет пользователь в режиме «объяснение → код» (`PLAN_FRONTEND.md`, решение 4). Порядок по ценности: BE-1 → BE-13 (снятие с продажи) → BE-11 (rate limit на логин, двухшаговый TOTP, JSON для 401) → **BE-12b (springdoc, по ревью R-1 делается первым бэкенд-пунктом)** → BE-2/BE-3 → BE-7 → BE-8 → остальное. Если BE-12b сделан раньше ADM-2 — **ADM-17 может быть не нужна**, типы генерируются сразу. Общий порядок с пробелами покупателя и Mini App — в `BACKEND_TODO.md`.

**Мобильная модерация (решение 5), критерии для ADM-5/6/8:**
- [ ] на ширине 390 px меню сворачивается в кнопку-бургер (Drawer слева);
- [ ] очередь — список ячеек, карточка отчёта — одна колонка, действия в `BottomBar`;
- [ ] диалоги revise/delete на телефоне открываются как bottom sheet (`Drawer`), на десктопе — `Dialog`.
