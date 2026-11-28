---
name: auto-skill-openapi-contract-delivery
description: Strategy for delivering OpenAPI contracts from Spring Boot backend to frontend repos — three variants (npm package, manual copy, deployed URL) with trade-offs
source: auto-skill
extracted_at: '2026-10-10T09:36:56.455Z'
---

# OpenAPI Contract Delivery — Three Variants

When a Spring Boot backend uses springdoc to generate OpenAPI specs and multiple frontend repos need TypeScript types from that spec, you must choose how to deliver the contract. This skill covers the three main patterns and their trade-offs.

## Prerequisites (backend, all variants)

1. **Add springdoc** to `build.gradle`:
   ```groovy
   implementation 'org.springdoc:springdoc-openapi-starter-webmvc-ui:2.8.x'
   ```
   (2.8.x for Spring Boot 3.5.x; 2.7.x for 3.4.x.)

2. **Open `/v3/api-docs/**` in SecurityConfig** — add `permitAll()` for these paths. Without it, Spring Security returns 401 and frontends cannot fetch the spec.

3. **Verify locally**: `./gradlew bootRun` → `curl localhost:8080/v3/api-docs` returns JSON.

## Variant A: npm package (GitHub Packages)

Backend CI generates `openapi.json` → publishes as a versioned npm package (e.g. `@marketplace/api-contract`). Frontend installs it as `devDependency` and runs `openapi-typescript` from `node_modules/@marketplace/api-contract/openapi.json`.

**Плюсы**
- Версионирование: фронт ставит конкретную версию контракта.
- Нет дрейфа: пакет — единственный источник правды.
- Фронт полностью офлайн (JSON в `node_modules`).
- Автоматическая доставка: бэк-CI публикует → фронт-разработчик `npm install`.

**Минусы**
- Нужно настроить registry + токен (GitHub Packages).
- Больше тулинга на старте.

**Как:**
```json
// frontend package.json
"devDependencies": {
  "@marketplace/api-contract": "1.2.0"
}
```
```json
// frontend package.json scripts
"generate-types": "openapi-typescript node_modules/@marketplace/api-contract/openapi.json -o src/generated.ts"
```

## Variant B: Manual copy (ручная копия)

Backend developer saves `openapi.json` and manually copies it into each frontend repo (committing it). Frontend runs `openapi-typescript` from the local file.

**Плюсы**
- Фронт полностью офлайн — ни сети, ни деплоя, ни тулинга.
- Проще всего на старте.
- CI фронта не зависит от доступности бэка.

**Минусы**
- **Риск рассинхрона**: легко забыть пере-скопировать после изменения API. TypeScript ничего не подскажет — типы молча устареют.
- Несколько копий (по одной на фронт) — больше точек рассинхрона.

**Как:**
```json
// frontend package.json scripts
"generate-types": "openapi-typescript openapi.json -o src/generated.ts"
```
Файл кладётся в корень приложения: `openapi.json`.

**Смягчение риска:** в CI добавить `git diff --exit-code src/generated.ts` после `generate-types` — ловит «поменял openapi.json, но типы не перегенерил». Но **не** ловит «бэк изменился, а openapi.json не обновили».

## Variant C: Deployed backend URL

Frontend fetches `/v3/api-docs` from the deployed backend URL. Works in CI and locally.

**Плюсы**
- Один источник правды — всегда то, что реально работает в проде.
- Ноль тулинга на доставку: не нужны пакетный registry, токены, синхронизация копий.
- Фронт переезжает на новую версию контракта автоматически после редеплоя бэка.

**Минусы**
- Фронт-сборка/типы зависят от того, что бэк **задеплоен и доступен по сети**. Если бэк упал — генерация типов в CI упадёт.
- Типы отражают **задеплоенную** версию, а не последний коммит бэка: поменял эндпоинт, но не редеплоил → фронт получит старые типы.
- Нет явного версионирования контракта.

**Как:**
```json
// frontend package.json scripts
"generate-types": "openapi-typescript https://<url>/v3/api-docs -o src/generated.ts"
```

## Decision framework

| Критерий | A (npm) | B (ручная) | C (deployed URL) |
|---|---|---|---|
| Офлайн-сборка фронта | ✅ | ✅ | ❌ |
| Автоматическая доставка | ✅ | ❌ | ✅ |
| Зависимость от деплоя | ❌ | ❌ | ✅ |
| Сложность настройки | Средняя | Низкая | Низкая |
| Риск рассинхрона | Низкий | **Высокий** | Низкий |
| Версионирование | ✅ | ❌ | ❌ |

- **Соло-пет-проект, быстро начать** → B (ручная копия), но помнить про риск.
- **Команда, важна надёжность** → A (npm-пакет).
- **Бэк уже задеплоен, не хочешь возиться с пакетами** → C (deployed URL).

## OpenApiConfig — группы + security-схемы

When you need per-frontend specs (e.g. admin gets only admin endpoints, buyer gets only buyer endpoints), create `OpenApiConfig` with `GroupedOpenApi` beans.

```java
@Configuration
public class OpenApiConfig {

    @Bean
    public OpenAPI marketplaceOpenAPI() {
        return new OpenAPI()
            .info(new Info().title("Marketplace API").version("1.0.0"))
            .components(new Components()
                .addSecuritySchemes("Bearer", new SecurityScheme()
                    .type(SecurityScheme.Type.HTTP).scheme("bearer").bearerFormat("JWT"))
                .addSecuritySchemes("TelegramData", new SecurityScheme()
                    .type(SecurityScheme.Type.APIKEY)
                    .in(SecurityScheme.In.HEADER)
                    .name("X-Telegram-Data")));
    }

    @Bean
    public GroupedOpenApi inspectorApi() {
        return GroupedOpenApi.builder()
            .group("inspector")
            .pathsToMatch("/inspector/**")
            .addOpenApiCustomizer(api -> api.setSecurity(List.of(
                new SecurityRequirement().addList("TelegramData"))))
            .build();
    }

    @Bean
    public GroupedOpenApi adminApi() {
        return GroupedOpenApi.builder()
            .group("admin")
            .pathsToMatch("/admin/**")
            .addOpenApiCustomizer(api -> api.setSecurity(List.of(
                new SecurityRequirement().addList("Bearer"))))
            .build();
    }

    @Bean
    public GroupedOpenApi buyerApi() {
        return GroupedOpenApi.builder()
            .group("buyer")
            .pathsToMatch("/auth/**", "/cars/**", "/purchases/**", "/reports/**")
            .addOpenApiCustomizer(api -> api.setSecurity(List.of(
                new SecurityRequirement().addList("Bearer"))))
            .build();
    }
}
```

**Почему:** `GroupedOpenApi` splits `/v3/api-docs` into per-group endpoints (`/v3/api-docs/admin`, `/v3/api-docs/buyer`, etc.). Each group gets its own security scheme.

**Важно:** пути в `pathsToMatch` должны совпадать с реальными `@RequestMapping` контроллеров. Проверяй по коду: `ReportAccessController` мапится на `/reports` (не только `/reports/view`), `PayoutController` на `/admin/payouts`.

## @SecurityRequirements — публичные эндпоинты внутри защищённых групп

Когда группа имеет глобальный `SecurityRequirement` (например `admin` → `Bearer`), но внутри есть публичные эндпоинты (например `/admin/auth/**` — `permitAll`), springdoc пометит ВСЕ операции в группе как требующие `Bearer`. Чтобы исправить:

```java
@RestController
@RequestMapping("/admin/auth")
@SecurityRequirements   // ← пустой security: "публично"
public class AdminAuthController { ... }
```

```java
@RestController
@RequestMapping("/reports")
@SecurityRequirements   // ← группа buyer имеет Bearer, но /reports/view публичный
public class ReportAccessController {
    @GetMapping("/view")
    @SecurityRequirements   // ← можно и на уровне метода
    public ResponseEntity<ReportViewDto> view(...) { ... }
}
```

**Почему:** `@SecurityRequirements` (без параметров) говорит springdoc "этот контроллер/метод не требует аутентификации". Без него фронт будет думать, что даже публичные эндпоинты требуют токен.

## @Schema(requiredProperties=...) — обязательные поля в response-DTO

springdoc считает все поля **опциональными** по умолчанию (для ответов нет `@NotNull`). Это значит `field?: string` в TS вместо `field: string`. Для response-DTO проставляй `@Schema(requiredProperties=...)`:

```java
@Schema(requiredProperties = {"accessToken", "refreshToken", "expiresIn"})
public record AuthResponse(
    String accessToken, String refreshToken, Long expiresIn
) {}
```

```java
@Schema(requiredProperties = {"id", "kind", "s3Key", "status", "orderNo"})
public record ReportMediaDto(
    UUID id,
    @Schema(allowableValues = {"photo", "video"}) String kind,
    String s3Key,
    @Schema(allowableValues = {"pending", "confirmed"}) String status,
    int orderNo
) {}
```

**Правило:**
- На **запросах** (`@RequestBody`) полагайся на валидацию (`@NotNull`, `@NotBlank`) — springdoc сам распознаёт.
- На **ответах** (тип возврата) — ставь `@Schema(requiredProperties=...)`.
- Не помечай всё подряд — уважай семантику (например `email` ИЛИ `phoneNumber` в одном DTO — оба не `REQUIRED`).
- `@Schema(allowableValues=...)` даёт литеральные типы в TS (`"photo" | "video"`).

## Pre-commit hook (optional hygiene for backend)

If you store `openapi.json` in the backend repo (for Swagger UI, drift-check, etc.), a pre-commit hook can auto-regenerate when API files change:

```bash
#!/usr/bin/env bash
set -euo pipefail

changed=$(git diff --cached --name-only \
  | grep -E 'src/main/java/.*(Controller|Dto)\.java$|OpenApiConfig\.java|build\.gradle' || true)

[ -z "$changed" ] && exit 0

BASE="http://localhost:8080/v3/api-docs"
OUT="src/main/resources/static/openapi"

if curl -sf "$BASE" >/dev/null 2>&1; then
  mkdir -p "$OUT"
  curl -sf "$BASE/admin"     -o "$OUT/openapi-admin.json"
  curl -sf "$BASE/buyer"     -o "$OUT/openapi-buyer.json"
  curl -sf "$BASE/inspector" -o "$OUT/openapi-inspector.json"
  git add "$OUT"/*.json
  echo "pre-commit: OpenAPI regenerated -> $OUT/openapi-{admin,buyer,inspector}.json"
else
  echo "WARN pre-commit: backend not running on $BASE — openapi.json NOT regenerated."
  echo "     Run backend and commit again, or CI drift-check will catch it."
fi
exit 0
```

**Важно:** хук должен быть **мягким** (exit 0 на сбой генерации), иначе первая проблема с Docker заблокирует все коммиты. Настоящая страховка — drift-check в CI.

**Раздача хука:** хуки лежат в `.git/hooks/` и не шарятся между разработчиками. Положи скрипт в репо (`.githooks/`) и разово настрой:
```bash
git config core.hooksPath .githooks
```

## Common pitfalls

1. **springdoc considers all fields optional** by default. Add `@Schema(requiredMode = REQUIRED)` on DTOs for correct TS types (`field: string` not `field?: string`).
2. **Grouped specs**: springdoc can produce multiple groups (`/v3/api-docs/admin`, `/v3/api-docs/buyer`). Each frontend needs to know which group to fetch. For MVP, a single `/v3/api-docs` works fine.
3. **SecurityConfig must permit `/v3/api-docs/**`** — otherwise 401 blocks all variants.
4. **Pre-commit hook needs Docker/DB** — if unavailable, hook should warn and proceed, not block.
