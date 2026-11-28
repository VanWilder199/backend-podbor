# Деплой на VPS (вариант 1 — всё в Docker)

Инструкция по развёртыванию backend-приложения + PostgreSQL на VPS hoster.by.
S3-хранилище — внешнее, в docker-compose не входит (см. раздел 3).

---

## Обязательно для прода (не опционально)

> По итогам ревью (REVIEW_REPORT.md, S-13): без reverse-proxy в прод не выкатывать. Backend наружу не публикуется.

- **nginx перед бэкендом, HTTPS обязателен** — не «рекомендуется» (см. правку раздела 10 и docker-compose в разделе 5). Сертификат — Let's Encrypt или готовый инструмент панели hoster.by.
- **Три отдельных server-блока**, каждый отдаёт свою SPA и проксирует API на один и тот же бэкенд:
  - `site.by` — покупательский фронт;
  - `admin.site.by` — админка;
  - `app.site.by` — Mini App подборщика.

  В каждом блоке: `location /api/ { proxy_pass http://backend:8080/; }` (имя сервиса в compose — `backend`).
- **Backend-порт не публикуется наружу** — только по внутренней сети docker-compose, наружу торчит исключительно nginx (80/443).
- **Security-заголовки — свои для каждого vhost:**
  - покупатель (`site.by`): CSP по `PLAN_FRONTEND.md` WEB-11, `frame-ancestors 'none'`;
  - админка (`admin.site.by`): `frame-ancestors 'none'`, `script-src 'self'`;
  - Mini App (`app.site.by`): `frame-ancestors https://web.telegram.org`, `script-src 'self' https://telegram.org` (иначе Telegram не сможет встроить Mini App в iframe).
- **`log_format` без query string** для `/reports/view` и `/api/reports/view` — токен отчёта (`?token=...`) не должен попадать в access-лог nginx.
- **`JWT_SECRET` — только из env**, без дефолта в prod-профиле (раздел 2). Старый секрет из `application.yml` уже скомпрометирован историей git — при первом деплое сгенерировать новый.

### Бэкапы и мониторинг

- Регулярный бэкап Postgres и S3-бакета + периодическая проверка восстановления (не просто «бэкап создаётся», а «из бэкапа реально поднимается рабочая копия»).
- Алерты на сбой фоновых задач (`BePaidReconcileService`, `PayoutBatchScheduler`) — иначе о сбое узнают только из логов постфактум.

---

## Тестовый стенд на минимальном VPS (актуальный путь, файлы в `deploy/`)

Всё на одной машине, прокси — **Caddy** (сам выпускает и продлевает сертификаты; заголовки, CSP и лог без токенов из раздела выше заложены в `deploy/Caddyfile`). Разделы 4–10 ниже — прежняя «ручная» инструкция, для тестового стенда используйте этот раздел.

```
:80/:443 → caddy ─ site.<хост>  → /srv/www/web   + /api/ → backend:8080
                  ─ admin.<хост> → /srv/www/admin + /api/ → backend:8080
                  ─ app.<хост>   → /srv/www/app   + /api/ → backend:8080
          compose (внутренняя сеть): backend · postgres · bot
          S3: внешний, hoster.by (в compose не входит)
```

**Размер VPS:** 2 vCPU, 2 ГБ RAM (лучше 4) + swap 2 ГБ. Лимиты памяти в `deploy/docker-compose.prod.yml`: backend 768 МБ (`-Xmx400m`), postgres 384 МБ, bot 128 МБ, caddy 128 МБ. 1 ГБ не хватит.

### Первая настройка VPS (один раз)

1. Обновить систему, поставить Docker (`docker compose` v2), `rsync`, `ufw`.
2. Создать не-root пользователя с SSH-ключом, отключить вход по паролю и под root.
3. `ufw allow 22,80,443/tcp && ufw enable`. Порты Postgres и backend наружу не открываются.
4. `swapfile` 2 ГБ.
5. `mkdir -p /opt/podbor /srv/www/{web,admin,app}`; пользователь должен иметь на них запись.
6. **Хосты.** Домена нет — используйте sslip.io: для IP `203.0.113.10` хосты `site.203-0-113-10.sslip.io`, `admin.…`, `app.…` указывают на этот IP без настройки DNS, Let's Encrypt выдаёт на них сертификаты. С настоящим доменом: три A-записи на IP VPS. Порты 80/443 должны быть доступны снаружи для выпуска сертификата.
7. На VPS: `cp prod.env.example prod.env` (файл приедет при первой выкладке, либо `scp`), заполнить, `chmod 600 prod.env`. Секреты генерируйте новые: `JWT_SECRET` — `openssl rand -base64 48`.

### Выкладка (каждый раз, с вашей машины)

```bash
deploy/deploy.sh deploy@203.0.113.10                 # backend + bot + admin + app
deploy/deploy.sh deploy@203.0.113.10 admin           # только админка
```

Скрипт собирает jar и образы **локально** под `linux/amd64` (на M-чипе без этого контейнер не запустится), переносит их через `docker save | ssh … docker load`, собирает фронты и кладёт `dist/` через `rsync`, обновляет compose и Caddyfile, перезапускает сервисы. На VPS ничего не собирается. `apps/web` пока не собирается (MUI, WEB-1) и по умолчанию пропускается. Flyway накатывает миграции при старте backend.

### Чего в коде не хватает для работающего стенда

| Что | Без этого |
|---|---|
| **B-31** — `frontendUrl`/`apiPublicUrl` вместо `localhost:8080` в `BePaidClient` | вебхук bePaid не придёт, оплата не завершится |
| **B-20** — `S3Properties.publicEndpoint` + CORS бакета с origin `https://app.<хост>` (методы `PUT`, `GET`, заголовок `Content-Type`) | загрузка фото с телефона; сначала проверьте, даёт ли hoster.by настроить CORS |
| **B-06** — rate limit `/admin/auth/*` | до него закройте `admin.*` по IP (пример в `Caddyfile`) |
| **B-07** — ротация `jwt.secret` | старый секрет остался в истории git и считается скомпрометированным. В проде значение приходит из `JWT_SECRET` (compose требует его через `:?`), локально — из `application-local.yml` |
| **B-81** — actuator health | healthcheck backend в compose |

Правки `application.yml` из раздела 2 **не нужны**: окруженческие значения читаются через явные плейсхолдеры — `JWT_SECRET` → `jwt.secret`, `APP_FRONTEND_URL` → `app.frontend-url`, `APP_API_PUBLIC_URL` → `app.api-public-url`. Имена переменных фиксированы буквально, поэтому в compose они пишутся с подчёркиваниями. `JWT_PRIVATE_KEY`/`JWT_PUBLIC_KEY` в `env.example` устарели — бэкенд читает один `jwt.secret`.

### Проверка и откат

- `docker compose -f docker-compose.prod.yml logs -f backend`; Caddy: `… logs caddy` (ошибки выпуска сертификата — первое место, где смотреть).
- В Telegram: `@BotFather` → Menu Button / `/newapp` на `https://app.<хост>`, `TELEGRAM_BOT_TOKEN` у бота и бэка один и тот же.
- Откат фронта: предыдущий `dist` не хранится — при необходимости делайте `rsync` в каталог с датой и меняйте симлинк. Откат backend: `podbor-backend:latest` перезаписывается; перед выкладкой тегируйте прежний образ (`docker tag podbor-backend:latest podbor-backend:prev`).
- Бэкапы: `docker compose exec postgres pg_dump -U $DB_USER $DB_NAME | gzip > …` по cron + проверка восстановления (O-1).

---

## 1. Что понадобится заранее

| Что | Где взять |
|---|---|
| VPS (IP, логин `root`, пароль/SSH-ключ) | панель hoster.by |
| S3-бакет + креды (`S3_ENDPOINT`, `S3_BUCKET`, `S3_ACCESS_KEY`, `S3_SECRET_KEY`, `S3_REGION`) | панель S3 hoster.by |
| bePaid ключи (`BEPAID_SHOP_ID`, `BEPAID_SECRET_KEY`, `BEPAID_WEBHOOK_SECRET`) | панель bePaid |
| Telegram bot token (`TELEGRAM_BOT_TOKEN`) | @BotFather |
| (рекомендую) домен | для `APP_FRONTEND_URL`, `APP_API_PUBLIC_URL` и HTTPS |
| (опционально) `UNISENDER_API_KEY` | если используешь email-рассылку |

---

## 2. Публичные адреса и секрет JWT

Конфигурация разложена по профилям: `application.yml` — общие значения и `${ENV:}`-плейсхолдеры,
`application-local.yml` — локальные значения (поднимается по умолчанию), `application-prod.yml` — логирование.
Прод получает всё из окружения, правок в yml для этого не требуется.

В `application.yml`:
```yaml
jwt:
  secret: ${JWT_SECRET:}
app:
  frontend-url: ${APP_FRONTEND_URL:}
  api-public-url: ${APP_API_PUBLIC_URL:}
```

- `APP_FRONTEND_URL` — сайт покупателя: ссылки в письмах и return-адреса bePaid
  (`/purchase/{purchaseId}/success|decline|fail|cancel`).
- `APP_API_PUBLIC_URL` — хост, на котором снаружи открыт только `/webhooks/*`; из него собирается
  `notification_url` для bePaid (`/webhooks/bepaid`).
- Если переменные не заданы в проде, старт падает на валидации `app.frontendUrl` / `app.apiPublicUrl`.

`JWT_SECRET` в проде обязателен, локально берётся значение из `application-local.yml`.

---

## 3. Как передаются секреты (важно)

Секреты **не пишутся** в `docker-compose.yml` и **не попадают в git**.

Схема:
```
файл .env (на сервере, не в git)
     │  docker compose автоматически читает .env и подставляет ${ИМЯ}
     ▼
docker-compose.yml → environment: → env-переменные контейнера backend
     ▼
Spring Boot: application.yml → ${JWT_SECRET:...} → читает из env
```

Правила:
- Секреты лежат в файле `.env` **рядом с `docker-compose.yml`** на сервере.
- `.env` **не коммитится** (уже в `.gitignore` — проверь, если нет, добавь).
- Все `${ИМЯ}` в `docker-compose.yml` подставляются из `.env`.
- Внутри контейнера backend переменные доступны как обычные env-переменные, Spring их читает через `${...}` в `application.yml`.

---

## 4. Dockerfile (backend)

Создай файл `Dockerfile` в корне проекта:

```dockerfile
FROM eclipse-temurin:21-jre
WORKDIR /app
COPY build/libs/*.jar app.jar
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "app.jar"]
```

---

## 5. docker-compose.yml

Создай `docker-compose.yml` в корне проекта:

```yaml
services:
  postgres:
    image: postgres:15-alpine
    container_name: marketplace-postgres
    environment:
      POSTGRES_DB: ${DB_NAME:-marketplace}
      POSTGRES_USER: ${DB_USER}
      POSTGRES_PASSWORD: ${DB_PASSWORD}
    volumes:
      - postgres_data:/var/lib/postgresql/data
    healthcheck:
      test: ["CMD-SHELL", "pg_isready -U ${DB_USER}"]
      interval: 5s
      timeout: 5s
      retries: 5
    restart: unless-stopped
    # НЕТ секции ports — бд недоступна извне, только по внутренней сети compose

  backend:
    build: .
    container_name: marketplace-backend
    environment:
      DB_URL: jdbc:postgresql://postgres:5432/${DB_NAME:-marketplace}
      DB_USER: ${DB_USER}
      DB_PASSWORD: ${DB_PASSWORD}
      JWT_SECRET: ${JWT_SECRET}
      APP_FRONTEND_URL: ${APP_FRONTEND_URL}
      APP_API_PUBLIC_URL: ${APP_API_PUBLIC_URL}
      S3_ENDPOINT: ${S3_ENDPOINT}
      S3_BUCKET: ${S3_BUCKET}
      S3_ACCESS_KEY: ${S3_ACCESS_KEY}
      S3_SECRET_KEY: ${S3_SECRET_KEY}
      S3_REGION: ${S3_REGION}
      BEPAID_SHOP_ID: ${BEPAID_SHOP_ID}
      BEPAID_SECRET_KEY: ${BEPAID_SECRET_KEY}
      BEPAID_WEBHOOK_SECRET: ${BEPAID_WEBHOOK_SECRET}
      BEPAID_TEST_MODE: ${BEPAID_TEST_MODE:-true}
      TELEGRAM_BOT_TOKEN: ${TELEGRAM_BOT_TOKEN}
      UNISENDER_API_KEY: ${UNISENDER_API_KEY}
    expose:
      - "8080"           # наружу НЕ публикуется — порт 80/443 держит nginx, см. «Обязательно для прода»
    depends_on:
      postgres:
        condition: service_healthy
    restart: unless-stopped

volumes:
  postgres_data:
```

Ключевое:
- у `postgres` **нет** `ports` — он недоступен извне, backend ходит к нему по внутренней сети через имя сервиса `postgres` (поэтому `DB_URL` = `jdbc:postgresql://postgres:...`, а не `localhost`).
- у `backend` тоже нет публичных `ports` (только `expose`) — перед ним обязателен nginx с тремя vhost (см. «Обязательно для прода» и раздел 10), который и публикует 80/443 наружу.

---

## 6. Файл `.env` (секреты)

Создай файл `.env` **на сервере** (не коммить). Шаблон:

```bash
# --- База данных ---
DB_USER=marketplace
DB_PASSWORD=сгенерируй_надёжный_пароль
DB_NAME=marketplace

# --- Безопасность ---
# сгенерируй: openssl rand -base64 48
JWT_SECRET=...

# --- Публичный адрес (домен или http://<IP>) ---
APP_FRONTEND_URL=https://<домен_или_IP>
APP_API_PUBLIC_URL=https://api.<домен_или_IP>

# --- S3 (из панели hoster.by) ---
S3_ENDPOINT=https://s3.hoster.by        # или storage-1.s3hoster.by — сверь с панелью
S3_BUCKET=marketplace-media
S3_ACCESS_KEY=...
S3_SECRET_KEY=...
S3_REGION=us-east-1                     # или US, если требует hoster.by

# --- bePaid ---
BEPAID_SHOP_ID=...
BEPAID_SECRET_KEY=...
BEPAID_WEBHOOK_SECRET=...
BEPAID_TEST_MODE=false                  # в проде false!

# --- Telegram ---
TELEGRAM_BOT_TOKEN=...

# --- Опционально ---
UNISENDER_API_KEY=
```

Защити файл от чтения другими пользователями сервера:
```bash
chmod 600 .env
```

---

## 7. Сборка и заливка на сервер

**С локальной машины:**
```bash
# 1. собрать jar (из корня проекта)
./gradlew bootJar

# 2. скопировать на сервер
scp build/libs/app-0.0.1-SNAPSHOT.jar root@<IP>:/opt/marketplace/
scp Dockerfile docker-compose.yml root@<IP>:/opt/marketplace/
```

**Или** проще — склонировать репозиторий прямо на сервере и собрать там:
```bash
ssh root@<IP>
git clone <url_репо> /opt/marketplace
cd /opt/marketplace
./gradlew bootJar
```

---

## 8. Запуск на сервере

```bash
cd /opt/marketplace

# создать .env (раздел 6), затем:
docker compose up -d --build

# посмотреть логи
docker compose logs -f backend

# остановить
docker compose down
```

При первом старте Flyway автоматически накатит миграции БД (они в `db/migration`).

---

## 9. Проверка после деплоя

```bash
# backend отвечает?
curl -s http://<IP>/   # или /actuator/health, если подключил

# s3-совместимость (см. PLAN_REPORT_VIEW.md):
S3_ENDPOINT=... S3_BUCKET=... S3_ACCESS_KEY=... S3_SECRET_KEY=... ./gradlew s3SmokeTest
```

---

## 10. HTTPS и домен (обязательно для прода)

Схема из раздела 5 с публикацией backend напрямую по HTTP годится только для локальной проверки.
Для прода HTTPS и nginx — не рекомендация, а обязательное условие (см. «Обязательно для прода» в начале документа):
reverse-proxy (nginx / Caddy) на том же VPS перед `backend:8080`, с тремя server-блоками
(`site.by` / `admin.site.by` / `app.site.by`) и TLS-сертификатом (Let's Encrypt либо готовый инструмент панели hoster.by).
`APP_FRONTEND_URL` = `https://<домен>`, `APP_API_PUBLIC_URL` = `https://api.<домен>` (отдельный vhost только под `/webhooks/*`).

---

## Порядок действий (сводка)

1. Внести правки из раздела 2 (jwt.secret, публичные адреса) → закоммитить.
2. Создать `Dockerfile` (раздел 4) и `docker-compose.yml` (раздел 5).
3. Собрать jar / залить на сервер (раздел 7).
4. Создать `.env` на сервере (раздел 6) с реальными секретами.
5. `docker compose up -d --build` (раздел 8).
6. Проверить (раздел 9).
7. Поднять nginx с тремя vhost, HTTPS и заголовками (раздел 10) — без этого шага в прод не выкатывать.