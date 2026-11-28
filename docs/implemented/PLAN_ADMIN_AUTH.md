# Block 2 — авторизация администратора (email + BCrypt + TOTP)

## Контекст

Сейчас в проекте два security-чейна: `/inspector/**` (Telegram HMAC) и всё остальное (JWT, `anyRequest().authenticated()` — то есть **любой** валидный JWT, вне зависимости от роли, пропускается куда угодно). Таблица `admins` (`email CITEXT UNIQUE`, `password_hash`, `totp_secret`) уже создана миграцией `V002__create_auth_tables.sql`, но кода под неё нет вообще — ни сервиса, ни контроллера, ни проверки роли.

Это Блок 2 из `IMPLEMENTATION_PLAN.md`. Он блокирует Блок 8 (модерация) и Блок 11 (admin-панель) — оба требуют роль `ADMIN` в JWT и email+TOTP-логин. Без него отчёт, дошедший до `pending_review` (Блок 7 уже это умеет), физически некому одобрить — застревает навсегда.

Планируем **только** сам логин + включение TOTP + разграничение по роли. Бизнес-эндпоинты модерации (`/admin/reports/**`) — предмет отдельного Блока 8, сюда не входят.

---

## Зафиксированные решения

1. **Без refresh-токена для админа.** `refresh_tokens.user_id` — `NOT NULL REFERENCES users(id)`, а `admins` — отдельная несвязанная таблица; переиспользовать `JwtService.issueTokens(...)` для админа нельзя (упадёт на FK при попытке `INSERT INTO refresh_tokens`). Заводить параллельную `admin_refresh_tokens` таблицу ради MVP-логина — overkill: админов мало, логинятся редко, повторный вход по истечении access-токена не проблема. Используем `jwtService.generateAccessToken(...)` напрямую (тот метод уже ни от чего не зависит, кроме `key`/`accessExpiration`) — `AdminAuthService` не трогает `issueTokens`/`rotateRefreshToken`, они остаются исключительно buyer-flow.
2. **Нет self-service регистрации админа.** `IMPLEMENTATION_PLAN.md` фиксирует только `login` и `setup-totp` — эндпоинта `POST /admin/register` нет и не будет: учётку (`email` + `password_hash` через bcrypt) заводит ops напрямую в БД (`INSERT INTO admins ...` вручную). В тестах — то же самое: `@BeforeEach` вставляет строку через `DSLContext` с уже захэшированным паролем, как уже делает `InspectorFlowTest` для своих fixtures.
3. **`setup-totp` требует email+password, а не просто email.** Раз эндпоинт публичный (админ ещё без JWT — TOTP только предстоит настроить), кто угодно, узнав один email, не должен суметь сам себе сгенерировать секрет. Пароль подтверждает, что это легитимный владелец аккаунта. Если `totp_secret` уже проставлен — `409 ADMIN_TOTP_ALREADY_CONFIGURED` (без флоу "перевыпустить TOTP" — в MVP это делает ops напрямую в БД, `UPDATE admins SET totp_secret = NULL`).
4. **`login` без настроенного TOTP — явная ошибка, а не NPE.** Если `totp_secret IS NULL`, а клиент уже шлёт `totpCode` — `409 ADMIN_TOTP_NOT_CONFIGURED`, а не попытка сверить код с `null`-секретом.
5. **Неверные email И неверный пароль дают один и тот же код ошибки.** `401 ADMIN_INVALID_CREDENTIALS` что для "email не найден", что для "пароль не совпал" — стандартная защита от user enumeration на публичном логин-эндпоинте (в отличие от `INSPECTOR_NOT_FOUND`/`USER_NOT_FOUND`, которые возвращаются на уже-авторизованных путях и это ОК их различать).
6. **Библиотека TOTP — `dev.samstevens.totp`**, как и зафиксировано в `IMPLEMENTATION_PLAN.md`. Реализует RFC 6238 "из коробки" (совместимо с Google Authenticator/Authy), не нужно руками писать HMAC-подсчёт кода и окно валидности.
7. **QR-код не рендерим на бэкенде.** Библиотека умеет генерить PNG (`ZXing`-обёртка), но для MVP достаточно вернуть `otpauth://` URI строкой — фронт сам отрисовывает QR из строки (любая QR-JS-библиотека). Не тащим лишнюю зависимость ради одной картинки.
8. **Роль впервые становится ограничивающей, а не просто "authenticated".** До сих пор везде было `anyRequest().authenticated()` — то есть JWT покупателя пропускал бы на `/admin/**`, если бы туда был роут. Добавляем `adminChain` @Order(2) с `.anyRequest().hasRole("ADMIN")`, дефолтный чейн сдвигается на @Order(3). Именно поэтому нужен ещё и `AccessDeniedHandler`: `403` из-за несовпадения роли выбрасывается **внутри filter chain**, до контроллера — `GlobalExceptionHandler` (`@RestControllerAdvice`) туда не дотягивается, он ловит исключения только из уровня диспетчера/контроллера.
9. **`GET /admin/me` — единственный "бизнес"-эндпоинт в этом блоке.** Не относится к TOTP/логину напрямую, но без него нечем end-to-end проверить, что `hasRole("ADMIN")` в `adminChain` реально работает (в Блоке 2 больше никаких `/admin/**` роутов ещё нет — все они в Блоке 8/11). Тот же приём, что уже есть `GET /inspector/me` для проверки Telegram-чейна. Заодно — минимальный шаблон, как будущие admin-контроллеры достают текущего админа: `@AuthenticationPrincipal UUID adminId` (у `JwtAuthFilter` principal — голый `UUID`, тот же приём уже использует `CarController`, для JWT-чейна отдельного "AdminUser"-объекта, как `TelegramUser` у Telegram-чейна, не нужно).
10. **Новая Flyway-миграция не нужна.** `admins.password_hash`/`totp_secret` уже существуют с `V002`. Если у кого-то в `build/generated-sources/jooq` ещё нет класса `Admins` — значит, локально просто не гонялась кодогенерация после `V002`; в рамках этого блока это не отдельный шаг, `generateJooq` в любом случае перезапускается на шаге 1 (см. "Порядок реализации").

---

## Новые технические приёмы — что это и зачем

### A. `dev.samstevens.totp` — генерация секрета и проверка кода

```java
SecretGenerator secretGenerator = new DefaultSecretGenerator();       // Base32-секрет
String secret = secretGenerator.generate();

CodeVerifier verifier = new DefaultCodeVerifier(new DefaultCodeGenerator(), new SystemTimeProvider());
verifier.setTimePeriod(30);                    // окно генерации кода — 30 сек (стандарт RFC 6238)
verifier.setAllowedTimePeriodDiscrepancy(1);    // ±1 шаг = ±30 сек — ровно то, что зафиксировано в IMPLEMENTATION_PLAN.md
boolean valid = verifier.isValidCode(secret, submittedCode);

QrData data = new QrData.Builder()
        .label(admin.getEmail())
        .issuer("Marketplace Admin")
        .secret(secret)
        .algorithm(HashingAlgorithm.SHA1)
        .digits(6)
        .period(30)
        .build();
String otpAuthUri = data.getUri();   // "otpauth://totp/Marketplace%20Admin:email@x.com?secret=...&issuer=..."
```
`setAllowedTimePeriodDiscrepancy(1)` — единственный "нетривиальный" параметр: без него код, введённый на границе 30-секундного окна (например, сервер и телефон разошлись на пару секунд), давал бы ложный `ADMIN_TOTP_INVALID`. `SecretGenerator`/`CodeVerifier` — стейтлес, инстанцируются один раз как бины (`@Bean` в новом `config/TotpConfig.java` либо прямо полями в `AdminAuthService` — в проекте уже есть прецедент разового `@Bean`-класса ради конфигурации стороннего SDK, см. `S3Config`).

### B. Несколько `SecurityFilterChain` с `@Order` — правило порядка

Spring Security перебирает чейны по возрастанию `@Order` и применяет **первый**, чей `securityMatcher` подошёл под путь запроса. Сейчас: `inspectorChain` (`@Order(1)`, `/inspector/**`) → `defaultChain` (`@Order(2)`, всё остальное). Если просто дописать проверку роли в `defaultChain`, она зацепит и `/auth/**`, и `/cars/**`, и будущие buyer-эндпоинты — не то, что нужно. Правильно — отдельный чейн с собственным `securityMatcher("/admin/**")`, вставленный **между** `inspectorChain` и `defaultChain` по номеру:
- `inspectorChain` — `@Order(1)`, без изменений;
- `adminChain` (новый) — `@Order(2)`, матчит `/admin/**`;
- `defaultChain` — `@Order(3)` (было `2`), матчит всё остальное, без изменений в логике.

Порядок в `authorizeHttpRequests` внутри `adminChain` тоже важен: `.requestMatchers("/admin/auth/**").permitAll()` обязано стоять **раньше** `.anyRequest().hasRole("ADMIN")` — Spring Security берёт первое совпавшее правило по порядку объявления, не "самое специфичное".

### C. `AccessDeniedHandler` — почему `GlobalExceptionHandler` не перехватит `403` по роли

`GlobalExceptionHandler` — `@RestControllerAdvice`, он оборачивает исключения, вылетевшие из **контроллеров** (через `DispatcherServlet`). Проверка `hasRole("ADMIN")` физически выполняется в `FilterSecurityInterceptor` — это сервлет-фильтр, отрабатывает *до* `DispatcherServlet`, контроллер даже не вызывается. `AccessDeniedException` оттуда ловит не `@RestControllerAdvice`, а `ExceptionHandlingConfigurer.accessDeniedHandler(...)` — ровно тот же механизм, что уже используется для `401` (`authenticationEntryPoint`, объявлен как `@Bean` в `SecurityConfig`). Симметрично заводим `@Bean AccessDeniedHandler` рядом:

```java
@Bean
public AccessDeniedHandler accessDeniedHandler() {
    return (request, response, ex) -> response.sendError(HttpServletResponse.SC_FORBIDDEN);
}
```
(Простой `sendError`, как и у существующего `authenticationEntryPoint` — без `ProblemDetail`-тела, чтобы не вводить новый формат ответа именно для этого одного случая; если позже понадобится единый JSON-формат для всех ошибок security-уровня, это отдельная правка сразу для обоих хендлеров.)

### D. `generateAccessToken` напрямую, а не `issueTokens`

`JwtService.issueTokens(userId, email, role)` = `generateAccessToken(...)` + `refreshToken(...)` (последний пишет в `refresh_tokens` с FK на `users`). Для админа нужен только access-токен (решение №1) — вызываем `jwtService.generateAccessToken(admin.getId(), admin.getEmail(), "ADMIN")` напрямую, `JwtService` в остальном не меняется ни строчкой.

---

## `build.gradle` — новая зависимость

```gradle
implementation 'dev.samstevens.totp:totp:1.7.1'
```
Рядом с уже существующим блоком `jjwtVersion`/`bucket4jVersion` — можно так же завести `totpVersion = '1.7.1'` в `ext`, для единообразия с остальными версионируемыми зависимостями.

---

## Новые `ErrorCode` (в `shared/exception/ErrorCode.java`)

| Код | HTTP | Когда |
|---|---|---|
| `ADMIN_INVALID_CREDENTIALS` | 401 | email не найден ИЛИ пароль не совпал (намеренно не различаем) |
| `ADMIN_TOTP_NOT_CONFIGURED` | 409 | `login` вызван, а `totp_secret IS NULL` — нужно сперва `setup-totp` |
| `ADMIN_TOTP_ALREADY_CONFIGURED` | 409 | `setup-totp` вызван повторно — `totp_secret` уже проставлен |
| `ADMIN_TOTP_INVALID` | 401 | TOTP-код не прошёл проверку `CodeVerifier` |

---

## DTO (пакет `auth/dto`, рядом с `AuthResponse`)

```java
public record AdminLoginRequest(@NotBlank String email, @NotBlank String password, @NotBlank String totpCode) {}
public record AdminSetupTotpRequest(@NotBlank String email, @NotBlank String password) {}

public record AdminAuthResponse(String accessToken, Long expiresIn) {}          // без refreshToken — решение №1
public record AdminTotpSetupResponse(String secret, String otpAuthUri) {}

public record AdminDto(UUID id, String email) {}
```

---

## `auth/AdminAuthService.java` (новый файл, рядом с `OtpService.java`)

```java
@Service
@RequiredArgsConstructor
public class AdminAuthService {
    private final DSLContext dsl;
    private final PasswordEncoder passwordEncoder;   // существующий бин из SecurityConfig
    private final JwtService jwtService;
    private final JwtProperties jwtProperties;
    private final SecretGenerator secretGenerator = new DefaultSecretGenerator();
    private final CodeVerifier codeVerifier = buildVerifier(); // setTimePeriod(30) + setAllowedTimePeriodDiscrepancy(1)

    public AdminAuthResponse login(AdminLoginRequest req) {
        AdminsRecord admin = requireAdminByCredentials(req.email(), req.password());

        if (admin.getTotpSecret() == null) {
            throw new AppException(ErrorCode.ADMIN_TOTP_NOT_CONFIGURED);
        }
        if (!codeVerifier.isValidCode(admin.getTotpSecret(), req.totpCode())) {
            throw new AppException(ErrorCode.ADMIN_TOTP_INVALID);
        }

        String accessToken = jwtService.generateAccessToken(admin.getId(), admin.getEmail(), "ADMIN");
        return new AdminAuthResponse(accessToken, jwtProperties.getAccessTokenExpiration() * 60L);
    }

    @Transactional
    public AdminTotpSetupResponse setupTotp(AdminSetupTotpRequest req) {
        AdminsRecord admin = requireAdminByCredentials(req.email(), req.password());

        if (admin.getTotpSecret() != null) {
            throw new AppException(ErrorCode.ADMIN_TOTP_ALREADY_CONFIGURED);
        }

        String secret = secretGenerator.generate();
        dsl.update(ADMINS).set(ADMINS.TOTP_SECRET, secret).where(ADMINS.ID.eq(admin.getId())).execute();

        return new AdminTotpSetupResponse(secret, buildOtpAuthUri(admin.getEmail(), secret));
    }

    public AdminDto getCurrentAdmin(UUID adminId) {
        AdminsRecord admin = dsl.selectFrom(ADMINS).where(ADMINS.ID.eq(adminId)).fetchOne();
        if (admin == null) throw new AppException(ErrorCode.ADMIN_INVALID_CREDENTIALS); // JWT валиден, но админа удалили — крайний случай
        return new AdminDto(admin.getId(), admin.getEmail());
    }

    private AdminsRecord requireAdminByCredentials(String email, String password) {
        AdminsRecord admin = dsl.selectFrom(ADMINS).where(ADMINS.EMAIL.eq(email)).fetchOne();
        if (admin == null || !passwordEncoder.matches(password, admin.getPasswordHash())) {
            throw new AppException(ErrorCode.ADMIN_INVALID_CREDENTIALS);
        }
        return admin;
    }
}
```
`requireAdminByCredentials` — тот же приём, что `requireOwnedReport`/`requireEditableReport` в `ReportServiceImpl`: общая приватная guard-проверка, переиспользуемая `login`-ом и `setupTotp`-ом, вместо копипасты двух условий в каждом методе.

`ADMINS.EMAIL.eq(email)` сравнение регистронезависимое "бесплатно" — колонка `CITEXT` с самого начала (`V002`), никакого `lower(...)`/доп. кода не нужно.

---

## `auth/AdminAuthController.java` + `auth/AdminController.java`

Два контроллера, не один — `AdminAuthController` живёт под `/admin/auth/**` (публичная часть, `permitAll` в `adminChain`), `AdminController` — под `/admin/**` (защищённая роль `ADMIN`). Та же причина, по которой в Блоке 7 завели отдельный `ReportController`, а не расширяли `InspectorController`: разный security-периметр эндпоинтов — повод для разных классов, а не аннотаций на отдельных методах одного класса.

```java
@RestController
@RequestMapping("/admin/auth")
@RequiredArgsConstructor
public class AdminAuthController {
    private final AdminAuthService adminAuthService;

    @PostMapping("/login")
    public ResponseEntity<AdminAuthResponse> login(@Valid @RequestBody AdminLoginRequest req) {
        return ResponseEntity.ok(adminAuthService.login(req));
    }

    @PostMapping("/setup-totp")
    public ResponseEntity<AdminTotpSetupResponse> setupTotp(@Valid @RequestBody AdminSetupTotpRequest req) {
        return ResponseEntity.ok(adminAuthService.setupTotp(req));
    }
}
```

```java
@RestController
@RequestMapping("/admin")
@RequiredArgsConstructor
public class AdminController {
    private final AdminAuthService adminAuthService;

    @GetMapping("/me")
    public ResponseEntity<AdminDto> me(@AuthenticationPrincipal UUID adminId) {
        return ResponseEntity.ok(adminAuthService.getCurrentAdmin(adminId));
    }
}
```

---

## `config/SecurityConfig.java` — правки

1. Новый бин `adminChain` (`@Order(2)`), `defaultChain` меняет `@Order(2)` → `@Order(3)`.
2. Новый бин `accessDeniedHandler()`.
3. `adminChain` переиспользует существующий `JwtAuthFilter` (тот же фильтр, что и в `defaultChain` — он ничего не знает про конкретный чейн, просто кладёт `role` из JWT в `SecurityContext`; ограничение по роли делает `authorizeHttpRequests`, не сам фильтр).

```java
@Bean @Order(2)
public SecurityFilterChain adminChain(
        HttpSecurity http,
        JwtService jwtService,
        AuthenticationEntryPoint authenticationEntryPoint,
        AccessDeniedHandler accessDeniedHandler
) throws Exception {
    http.securityMatcher("/admin/**")
            .csrf(AbstractHttpConfigurer::disable)
            .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
            .authorizeHttpRequests(auth -> auth
                    .requestMatchers("/admin/auth/**").permitAll()
                    .anyRequest().hasRole("ADMIN"))
            .exceptionHandling(ex -> ex
                    .authenticationEntryPoint(authenticationEntryPoint)
                    .accessDeniedHandler(accessDeniedHandler))
            .addFilterBefore(new JwtAuthFilter(jwtService), UsernamePasswordAuthenticationFilter.class);
    return http.build();
}

@Bean
public AccessDeniedHandler accessDeniedHandler() {
    return (request, response, ex) -> response.sendError(HttpServletResponse.SC_FORBIDDEN);
}
```
(`defaultChain` меняется только числом в `@Order(...)`, тело метода — без изменений.)

---

## Тесты

Новый `src/test/java/by/marketplace/auth/AdminAuthFlowTest.java extends AbstractIntegrationTest`. `@BeforeEach` — `dsl.truncate(ADMINS).cascade().execute()`, затем вставка тестового админа напрямую через `DSLContext` с `passwordEncoder.encode("test-password")` (тот же `PasswordEncoder`-бин, `@Autowired` в тест — как уже `passwordEncoder` используется внутри `OtpService`). Кейсы:

- `login` без TOTP-настройки (`totp_secret IS NULL` в фикстуре) → `409 ADMIN_TOTP_NOT_CONFIGURED`.
- `setup-totp` с неверным паролем → `401 ADMIN_INVALID_CREDENTIALS`, `totp_secret` в БД остался `NULL`.
- `setup-totp` успешно → `200`, тело содержит непустые `secret`/`otpAuthUri`; в БД `totp_secret` проставлен.
- `setup-totp` вызванный повторно (уже проставлен) → `409 ADMIN_TOTP_ALREADY_CONFIGURED`.
- `login` с валидным TOTP-кодом → `200`, есть `accessToken`; сгенерировать код в тесте тем же `DefaultCodeGenerator` от секрета, полученного на шаге `setup-totp` (никаких "магических" захардкоженных 6 цифр — код валиден только в текущем 30-секундном окне).
- `login` с неверным TOTP-кодом (например, `"000000"`, специально гарантированно не совпадающим) → `401 ADMIN_TOTP_INVALID`.
- `GET /admin/me` без токена → `401`.
- `GET /admin/me` с JWT покупателя (роль `BUYER`, получить через существующий OTP-флоу `AuthController`) → `403` — доказывает, что `hasRole("ADMIN")` действительно отсекает чужую роль, а не просто "authenticated".
- `GET /admin/me` с JWT админа (из успешного `login`) → `200`, `email` совпадает с фикстурой.

---

## Порядок реализации (чтобы компилировалось на каждом шаге)

1. `build.gradle` — добавить `dev.samstevens.totp`. `./gradlew flywayMigrate generateJooq` (миграций новых нет, но нужно на случай, если `Admins`-класс ещё не генерился) → `compileJava`.
2. Новые `ErrorCode` + DTO (`auth/dto/Admin*`).
3. `AdminAuthService` — `login`, потом `setupTotp`, потом `getCurrentAdmin`; компилировать после каждого метода.
4. `AdminAuthController` + `AdminController`.
5. `SecurityConfig` — `adminChain` + `accessDeniedHandler` + смена `@Order` у `defaultChain`.
6. `AdminAuthFlowTest`.
7. `./gradlew compileJava compileTestJava` после каждого шага (правило проекта).
8. `./gradlew test` — как и с `ReportContentFlowTest`, в этой sandbox-сессии Testcontainers не поднимет Docker (`docker.sock` закрыт политикой) — гонять `AdminAuthFlowTest` нужно будет в обычном окружении.
