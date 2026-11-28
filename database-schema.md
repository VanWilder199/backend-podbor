# Схема БД — Маркетплейс автоотчётов

20 таблиц · PostgreSQL · MVP

---

## Описание таблиц

**AUTH**

- `users` — покупатели, регистрация по телефону или email, soft delete (закон РБ о персональных данных)
- `otp_codes` — одноразовые коды для входа, TTL 5 мин, максимум 3 попытки ввода
- `otp_rate_limits` — защита от SMS-бомбинга, скользящее окно 1 час, максимум 3 отправки
- `refresh_tokens` — JWT refresh токены покупателей, хранится хэш, отозванные остаются для аудита
- `admins` — администраторы платформы, email + пароль + обязательная 2FA (TOTP)

**ПОДБОРЩИКИ**

- `inspector_companies` — компании подборщиков, фрилансер работает без компании (nullable)
- `inspectors` — верифицированные подборщики, идентификация через Telegram, статус: pending → verified → banned

**АВТО**

- `cars` — справочник автомобилей с av.by, создаётся при парсинге, несколько отчётов от разных подборщиков ссылаются на
  одну запись
- `report_requests` — запросы покупателей "хочу отчёт на эту машину", формирует список спроса для подборщиков

**ОТЧЁТЫ**

- `reports` — главная сущность, один подборщик + одна машина = одна запись, после первой продажи редактирование
  заблокировано

**ЧЕКЛИСТ И МЕДИА**

- `report_sections` — 7 секций чеклиста на каждый отчёт (кузов, ЛКП, салон, двигатель, ходовая, электрика, документы)
- `section_items` — ~45 параметров чеклиста, свободный текст + статус ok/warn/bad + комментарий
- `report_media` — все фото и видео отчёта, фото секций привязаны через section_id, видео и обязательные фото (одометр,
  VIN, подборщик, документы) глобальные

**ЗАМЕРЫ ЛКП**

- `paint_panels` — справочник панелей кузова, seeded через Flyway, не редактируется
- `paint_measurements` — замеры толщины ЛКП в мкм, несколько точек на панель (120 мкм = завод, 340 мкм = перекрас)

**КОММЕРЦИЯ**

- `purchases` — покупки отчётов, нельзя купить один и тот же отчёт дважды, но можно купить несколько отчётов на одну
  машину от разных подборщиков, суммы в копейках BYN
- `report_access_tokens` — токены доступа к странице отчёта, TTL 30 дней, открывают отчёт без логина
- `idempotency_keys` — защита от двойного начисления при повторных вебхуках bePaid
- `inspector_payouts` — начисления подборщикам, gross / fee / net за каждую продажу

**МОДЕРАЦИЯ И УВЕДОМЛЕНИЯ**

- `moderation_log` — лог действий администратора по каждому отчёту, полная история итераций
- `notifications` — лог всех отправленных email и SMS, источник правды для ретрая

---

## Связи между таблицами

- `refresh_tokens.user_id` → `users.id`
- `inspectors.company_id` → `inspector_companies.id`
- `report_requests.buyer_id` → `users.id`
- `report_requests.car_id` → `cars.id`
- `reports.car_id` → `cars.id`
- `reports.inspector_id` → `inspectors.id`
- `report_sections.report_id` → `reports.id`
- `section_items.section_id` → `report_sections.id`
- `report_media.report_id` → `reports.id`
- `report_media.section_id` → `report_sections.id` (nullable)
- `paint_measurements.report_id` → `reports.id`
- `paint_measurements.panel_id` → `paint_panels.id`
- `purchases.buyer_id` → `users.id`
- `purchases.report_id` → `reports.id`
- `purchases.car_id` → `cars.id`
- `report_access_tokens.purchase_id` → `purchases.id`
- `report_access_tokens.buyer_id` → `users.id`
- `inspector_payouts.inspector_id` → `inspectors.id`
- `inspector_payouts.purchase_id` → `purchases.id`
- `moderation_log.report_id` → `reports.id`
- `moderation_log.admin_id` → `admins.id`
- `notifications.buyer_id` → `users.id` (nullable)
- `notifications.inspector_id` → `inspectors.id` (nullable)

---

## Индексы

Минимальный набор для старта 1000–5000 пользователей. Каждый индекс либо гарантирует бизнес-правило (UNIQUE), либо
покрывает hot path. Остальные — по факту медленных запросов в Sentry.

- `reports_car_inspector_idx` — `UNIQUE (car_id, inspector_id)` — один подборщик не может создать два отчёта на одну
  машину, защита от гонки при двойном нажатии
- `otp_codes_lookup_idx` — `(destination, expires_at) WHERE consumed_at IS NULL` — hot path на каждом логине, partial
  держит индекс маленьким
- `purchases_one_per_report` — `UNIQUE (buyer_id, report_id) WHERE status IN ('pending','paid')` — нельзя купить один и
  тот же отчёт дважды, разные отчёты на одну машину — можно
- `refresh_tokens_hash_idx` — `UNIQUE (token_hash) WHERE revoked_at IS NULL` — hot path при обновлении access token
  каждые 15 мин, partial исключает отозванные токены

**Замечания:**

- Если появится soft-delete отчётов — добавить `WHERE deleted_at IS NULL` к `reports_car_inspector_idx`
- Нужен фоновый job переводящий зависшие `pending` покупки в `failed` — иначе покупатель закрывший вкладку bePaid не
  сможет купить снова

---

## Mermaid ERD (импорт в Miro)

### 1. Auth — авторизация и пользователи

```mermaid
erDiagram
    users {
        UUID id PK
        VARCHAR phone
        CITEXT email
        VARCHAR status
        TIMESTAMPTZ deleted_at
    }

    admins {
        UUID id PK
        CITEXT email
        VARCHAR password_hash
        VARCHAR totp_secret
    }

    otp_codes {
        UUID id PK
        VARCHAR channel
        VARCHAR destination
        VARCHAR code_hash
        INT attempts
        TIMESTAMPTZ expires_at
        TIMESTAMPTZ consumed_at
    }

    otp_rate_limits {
        UUID id PK
        VARCHAR destination
        VARCHAR channel
        INT send_count
        TIMESTAMPTZ window_start
        TIMESTAMPTZ blocked_until
    }

    refresh_tokens {
        UUID id PK
        UUID user_id FK
        VARCHAR token_hash
        TIMESTAMPTZ expires_at
        TIMESTAMPTZ revoked_at
    }

    users ||--o{ refresh_tokens : "has"
```

### 2. Подборщики

```mermaid
erDiagram
    inspector_companies {
        UUID id PK
        VARCHAR name
        VARCHAR city
        VARCHAR logo_url
    }

    inspectors {
        UUID id PK
        BIGINT telegram_user_id
        UUID company_id FK
        VARCHAR display_name
        VARCHAR status
    }

    inspector_companies ||--o{ inspectors : "employs"
```

### 3. Авто и запросы

```mermaid
erDiagram
    cars {
        UUID id PK
        VARCHAR vin
        VARCHAR avby_listing_url
        VARCHAR make
        VARCHAR model
        INT year
        VARCHAR listing_status
    }

    report_requests {
        UUID id PK
        UUID buyer_id FK
        UUID car_id FK
        CITEXT email
        VARCHAR status
    }

    cars ||--o{ report_requests : "requested for"
```

### 4. Отчёты — структура и содержимое

```mermaid
erDiagram
    reports {
        UUID id PK
        UUID car_id FK
        UUID inspector_id FK
        INT version_no
        VARCHAR status
        BIGINT price_byn
        TEXT conclusion_text
        TEXT stop_factors
    }

    report_sections {
        UUID id PK
        UUID report_id FK
        VARCHAR section_key
        INT order_no
        TEXT summary
    }

    section_items {
        UUID id PK
        UUID section_id FK
        VARCHAR item_key
        VARCHAR status
        VARCHAR comment
        INT order_no
    }

    report_media {
        UUID id PK
        UUID report_id FK
        UUID section_id FK
        VARCHAR kind
        VARCHAR mandatory_type
        VARCHAR s3_key
        INT order_no
    }

    paint_panels {
        UUID id PK
        VARCHAR code
        VARCHAR name_ru
        INT order_no
    }

    paint_measurements {
        UUID id PK
        UUID report_id FK
        UUID panel_id FK
        VARCHAR spot
        INT thickness_um
        TEXT note
    }

    reports ||--o{ report_sections : "has"
    reports ||--o{ report_media : "has"
    reports ||--o{ paint_measurements : "has"
    report_sections ||--o{ section_items : "contains"
    report_sections ||--o{ report_media : "has photos"
    paint_panels ||--o{ paint_measurements : "measured in"
```

### 5. Коммерция — покупки и выплаты

```mermaid
erDiagram
    purchases {
        UUID id PK
        UUID buyer_id FK
        UUID report_id FK
        UUID car_id FK
        BIGINT amount_byn
        VARCHAR status
        TIMESTAMPTZ paid_at
    }

    report_access_tokens {
        UUID id PK
        UUID purchase_id FK
        UUID buyer_id FK
        VARCHAR token_hash
        TIMESTAMPTZ expires_at
        TIMESTAMPTZ revoked_at
    }

    idempotency_keys {
        UUID id PK
        VARCHAR key
        TIMESTAMPTZ processed_at
        JSONB payload_json
    }

    inspector_payouts {
        UUID id PK
        UUID inspector_id FK
        UUID purchase_id FK
        BIGINT gross_byn
        BIGINT fee_byn
        BIGINT net_byn
        VARCHAR status
    }

    purchases ||--o{ report_access_tokens : "grants"
    purchases ||--o{ inspector_payouts : "triggers"
```

### 6. Модерация и уведомления

```mermaid
erDiagram
    moderation_log {
        UUID id PK
        UUID report_id FK
        UUID admin_id FK
        VARCHAR action
        TEXT reason_text
    }

    notifications {
        UUID id PK
        UUID buyer_id FK
        UUID inspector_id FK
        VARCHAR channel
        VARCHAR event_type
        VARCHAR status
    }
```
