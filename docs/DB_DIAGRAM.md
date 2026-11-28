# Схема связей БД

> Только связи между таблицами (внешние ключи из миграций `V002`–`V011`).
> Описание полей и назначения таблиц — в `database-schema.md`.
> Читать так: `A ──► B` значит «в таблице A есть колонка, ссылающаяся на B».
> Открывать в моноширинном шрифте (в IDE так по умолчанию).

## Общая схема

```
 ┌─────────┐        ┌────────────────┐
 │  users  │◄───────│ refresh_tokens │            (покупатели)
 └─────────┘        └────────────────┘
   ▲     ▲
   │     │          ┌────────────────┐        ┌────────┐
   │     └──────────│ report_requests│───────►│  cars  │
   │   buyer_id     └────────────────┘car_id  └────────┘
   │                                              ▲
   │ buyer_id                                     │ car_id
   │                                         ┌─────────┐  inspector_id  ┌────────────┐
   │                                         │ reports │───────────────►│ inspectors │
   │                                         └─────────┘                └────────────┘
   │                                           ▲ ▲ ▲ ▲                    │       ▲
   │                                           │ │ │ │                    │       │
   │      ┌────────────────────────────────────┘ │ │ └──────────┐         ▼       │
   │      │ report_id                            │ │            │  ┌─────────────────────┐
   │      │                                      │ │            │  │ inspector_companies │
   │      │                                      │ │            │  └─────────────────────┘
   │      │                                      │ │            │
   │      │             ┌────────────────────────┘ └──────┐     │
   │      │             │ report_id                       │     │ report_id
   │      │             │                                 │     │
   │      │      ┌──────────────┐                 ┌────────────┐ ┌─────────────────┐
   │      │      │report_section│◄────────────────│report_media│ │ moderation_log  │───► admins
   │      │      └──────────────┘   section_id    └────────────┘ └─────────────────┘ admin_id
   │      │             ▲
   │      │             │ section_id
   │      │    ┌─────────────────────┐
   │      │    │ report_section_item │
   │      │    └─────────────────────┘
   │      │
   │      │   ┌───────────────────┐  panel_id  ┌─────────────┐
   │      └───│ paint_measurement │───────────►│ paint_panel │
   │          └───────────────────┘            └─────────────┘
   │            (тоже report_id → reports)
   │
   │
   └──────────────────┐
                      │
              ┌───────────────┐  report_id  ┌─────────┐
              │   purchases   │────────────►│ reports │
              └───────────────┘             └─────────┘
                ▲           ▲
                │           │
   purchases_id │           │ purchase_id
                │           │
   ┌─────────────────────┐ ┌───────────────────┐  inspector_id   ┌────────────┐
   │ report_access_tokens│ │ inspector_payouts │───────────────►│ inspectors │
   └─────────────────────┘ └───────────────────┘                 └────────────┘
                                     │                                  ▲
                                     │ payout_batch_id (может быть NULL)│
                                     ▼                                  │ inspector_id
                              ┌────────────────┐                        │
                              │ payout_batches │────────────────────────┘
                              └────────────────┘
```

Без связей (стоят отдельно): `otp_codes`, `otp_rate_limits`, `idempotency_keys`, `admins` (на них ссылается только `moderation_log`).

## Тот же список связей, но простым текстом

```
users            ◄── refresh_tokens, report_requests, purchases
cars             ◄── report_requests, reports
inspector_companies ◄── inspectors            (company_id, необязателен)
inspectors       ◄── reports, inspector_payouts, payout_batches
reports          ◄── report_section, report_media, paint_measurement,
                     moderation_log, purchases
report_section   ◄── report_section_item, report_media
paint_panel      ◄── paint_measurement
admins           ◄── moderation_log
purchases        ◄── report_access_tokens (purchases_id), inspector_payouts
payout_batches   ◄── inspector_payouts    (payout_batch_id, может быть NULL)
```

`X ◄── Y` читается «Y ссылается на X».

## Цепочка денег (самое важное для B-90)

```
покупатель (users)
      │ платит за
      ▼
  purchases ──────────► report_access_tokens   (токен для просмотра)
      │
      │ одна покупка → одна выплата
      ▼
inspector_payouts ───► inspectors              (кому платим)
      │
      │ раз в месяц собирается в
      ▼
  payout_batches
```

## Где что защищено уникальностью

| Таблица | Ограничение | Смысл |
|---|---|---|
| `purchases` | `UNIQUE (report_id, buyer_id)` | один покупатель — одна покупка отчёта |
| `idempotency_keys` | `UNIQUE (idempotency_key)` | один webhook bePaid обрабатывается один раз |
| `inspector_payouts` | **нет** (будет `UNIQUE (purchase_id)`, B-90) | одна покупка — одна выплата |
