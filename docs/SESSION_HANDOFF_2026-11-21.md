# Передача контекста — 2026-11-21, ветка `improve-logic`

> Для новой сессии: прочитать этот файл целиком, затем `BACKEND_TODO.md` (осторожно: он отстаёт от кода),
> `frontend/PLAN_BACKEND_SYNC.md`, `frontend/PROGRESS.md` (§13), `DEPLOYMENT.md`.
> Ветка `improve-logic`, последний коммит `3547857`. В рабочей копии: `.gitignore` (мой, деплой) и
> незакоммиченный старт B-31 пользователя (`AppProperties.java`, три `application*.yml`).

## 1. Что сделано за последние сессии

**Бэкенд (в коммитах, сверено с кодом):** springdoc и три группы (`/v3/api-docs/{admin,buyer,inspector}`,
`src/main/resources/static/openapi/`), presigned `url` у медиа в админской карточке (`MediaUrlService`),
контекст модерации (очередь и карточка отдают `car`/`inspector`/`deletedAt`/счётчики/email админа),
миграции `V010`/`V011` (`submitted_at`, `updated_at`, `published_at`, `notified_at`), JSON-ошибки 401/403,
`GET /admin/me`, UniSender (`UnisenderConfig`, `UnisenderProperties`, `NotificationSender`), `@EnableScheduling`.

**Админка (`frontend/apps/admin`):** типы генерируются из `apps/admin/openapi.json` в
`src/api/generated.ts` (`npm run generate-types -w @podbor/admin`); адаптеры формы бэка → внутренняя модель в
`src/api/wire.ts`; моки отдают настоящую форму ответов; 555 тестов, typecheck и build зелёные.
Подробности — `frontend/PLAN_BACKEND_SYNC.md` и `frontend/PROGRESS.md` §13.

**Дизайн:** `packages/ui/src/theme.css` переписан в духе Revolut — белая страница, серые карточки без рамок,
кнопки/вкладки/бейджи-пилюли, крупные цифры (`text-amount-hero`), светлая и тёмная тема
(`prefers-color-scheme` + `data-theme` на `<html>`), акцент `#3b6cf6`. `PLAN_FRONTEND_DESIGN.md` обновлён.
Mini App подключён к Onest. Тёмные места: `text-background` вместо `text-white` на цветных плашках.

**Деплой:** `deploy/docker-compose.prod.yml`, `deploy/Caddyfile`, `deploy/deploy.sh`,
`deploy/Dockerfile.backend`, `deploy/prod.env.example`; `DEPLOYMENT.md` — новый раздел про тестовый VPS.
Compose проверен `docker compose config`; `Caddyfile` **не проверен** (нужен `/docker`).
Решение: HTTPS везде, отдельный хост `api.<host>`, снаружи открыт только `/webhooks/*`.

## 2. Актуальный статус `BACKEND_TODO.md` (сверено с кодом 2026-11-21)

Документ **отстаёт**: B-80, B-12, B-13, B-14, B-16 фактически сделаны, а помечены как нет.

**Сделано:** B-80, B-10, B-12, B-13, B-14, B-16, UniSender, `@EnableScheduling`.

**Не сделано (проверено в коде):**
- **B-31** — `BePaidClient.java:27-34` зашит на `http://localhost:8080`; в письмах `app.base-url`.
- **B-07** — `application.yml:20` дефолтный `jwt.secret`, секрет скомпрометирован историей git.
- **B-03** — гейта по `verified` нет; **B-05** — `deleted_at` в доступе к отчёту не проверяется.
- **B-01/B-02** — проверок владельца, префикса `s3Key` и лимитов размера в медиа не найдено.
- **B-21, B-30, B-32** — эндпоинтов «мои отчёты», `GET /reports?carId=`, `/purchases/{id}/view` нет.
- **B-06** — rate limit только для OTP покупателей (`OtpRateLimiter`), на `/admin/auth/**` нет.
- **B-23** — в openapi всё ещё `PaintMeasurementInput.panelId`; `panelCode` не внедрён.
- **B-90…B-92** — не подтверждено; в `PurchaseServiceImpl` есть проверка `previousStatus` (стр. 287), но
  идемпотентности `UPDATE … WHERE status='pending'` и проверки суммы/валюты с отказом не видно.

**Опечатка в бэке:** `AdminInspectorController` отдаёт `GET /admin/inspectors/me` вместо `/admin/inspectors`
(коммит `534577c`). Фронт ходит на `/admin/inspectors` → список подборщиков с живым бэком не откроется.
Решение владельца не получено.

## 3. B-31 — зафиксированные решения

1. Два свойства: `app.frontend-url` и `app.api-public-url`. Префикс `app` остаётся. Алиас `base-url` **убираем**.
2. Публичный адрес API — отдельный хост `api.<host>`, снаружи только `/webhooks/*` (вариант B).
   `notification_url = apiPublicUrl + "/webhooks/bepaid"`.
3. Return-адреса bePaid несут `purchaseId` в пути: `/purchase/{purchaseId}/success|decline|fail|cancel`.
   Роуты фронта правим (пока только `PLAN_FRONTEND.md`; `apps/web` ещё не собран, WEB-1).
4. `decline` и `fail` — разные адреса (разные тексты), `cancel` отдельно. Статус покупки всё равно из БД.
5. Валидация: `@Validated` на классе, на компонентах record `@NotBlank` + `@Pattern(regexp = "^https?://\\S+$")`.
6. Заглушки для локального запуска и тестов **в базовом** `application.yml`:
   `http://localhost:5173` (порт vite покупателя) и `http://localhost:8080`.
   В `application-prod.yml` — `${APP_FRONTEND_URL:}` и `${APP_API_PUBLIC_URL:}` (пустой дефолт → `@NotBlank`
   даёт понятную ошибку на старте). Имена env фиксированы с подчёркиваниями, т.к. плейсхолдеры явные.
7. Нормализация хвостового слэша — в компактном конструкторе record, безопасно к `null`.
8. `BePaidClient` получает `AppProperties` через конструктор (клиент уже знает структуру checkout).

## 4. Состояние кода B-31 у пользователя (не компилируется)

```java
@Validated
@ConfigurationProperties(prefix = "app")
public record AppProperties(String baseUrl) {
    @NotBlank("")
    String frontendUrl
}
```

Ошибки: компоненты record объявляются в заголовке, а не в теле; `@NotBlank` не имеет атрибута `value`
(только `message`); `baseUrl` не удалён; `apiPublicUrl` отсутствует.

Yml уже поправлены: в `application.yml` и `application-local.yml` новые ключи с localhost-значениями,
в `application-prod.yml` — `${APP_FRONTEND_URL}` / `${APP_API_PUBLIC_URL}` (без `:` — рекомендация перейти
на пустой дефолт), файл без перевода строки в конце. В local дублируются значения базы — можно убрать.

## 5. Указания для продолжения B-31

1. `AppProperties`: два компонента в заголовке с `@NotBlank` + `@Pattern`, `baseUrl` убрать; `compileJava` →
   ожидаемые ошибки в потребителях.
2. Компактный конструктор: null-safe обрезка хвостового `/`.
3. `application-prod.yml`: `${…:}` вместо `${…}`, перевод строки в конце.
4. `application-local.yml`: убрать блок `app:` (база уже даёт значения).
5. Потребители: `StartupLogger` (логировать оба адреса), `PurchaseServiceImpl:302` (`frontendUrl()`),
   `BePaidClient` (notification + 4 return-адреса с `purchaseId`).
6. Отдельным коммитом — письма в `ModerationServiceImpl:161` (подборщику) и `:174-175` (покупателю,
   ждавшему отчёт; ссылка `{frontendUrl}/cars/{carId}`).
7. Проверка: `./gradlew compileJava`, интеграционные тесты (нужен Docker), grep по `base-url|baseUrl`.
   Обновить `deploy/docker-compose.prod.yml` (`APP_BASEURL` → две новые переменные), `deploy/prod.env.example`,
   `DEPLOYMENT.md` (там `APP_BASE_URL`).

## 6. Очередь после B-31

B-07 (JWT-секрет) → B-90…B-92 (идемпотентность и проверки вебхука; без них нельзя принимать платежи) →
B-01…B-03 (доступ к медиа, гейт `verified`) → B-11, B-30, B-32 (путь покупателя) → остальное по `BACKEND_TODO.md`.

## 7. Отложено обсуждением

- **hoster.by:** неизвестен CORS на бакетах S3 (критично для B-20 и загрузки с телефона), регион в примерах —
  `BTC`, тенант-эндпоинт `storage-NNN.s3hoster.by`, трафик ~50 ГБ/мес на младших планах.
  Разбираться, когда пользователь займётся деплоем.
- IP allowlist bePaid — «оставить на потом».
- Cloudflare перед VPS — не решено; от этого зависит способ выпуска сертификата.

## 8. Правила работы (из CLAUDE.md и памяти)

- **Бэкенд пишет пользователь**, агент описывает проблему, варианты и ревьюит код. Фронтенд и дизайн —
  пишет агент.
- Ничего не запускать: ни dev-серверов, ни браузеров, ни заглушек. Только typecheck/build/тесты; живьём
  проверяет пользователь.
- Node 22: `export PATH="$HOME/.nvm/versions/node/v22.15.1/bin:$PATH"`.
  Проверки админки: `npm run typecheck -w @podbor/admin`, `npm test -w @podbor/admin`, `npm run build -w @podbor/admin`.
- Docker в песочнице недоступен без команды `/docker`.
- `frontend/apps/web` не собирается (импортирует MUI) — это WEB-1.
- Mini App: typecheck падает на `ReportHubPage.tsx` и `photoProcessing.test.ts`, 2 теста красные
  (`photoPipeline.test.ts`, `sectionStep.test.tsx`) — это MINI-08…10, которые ни разу не запускались.
  К дизайну и деплою отношения не имеют.
- `BACKEND_TODO.md` держать в актуальном состоянии: перед чтением сверяться с кодом.
