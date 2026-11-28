# Сквозной блок — логирование

## Контекст

Логов в приложении мало, и они распределены неравномерно: на всё `src/main` приходится **17 вызовов** `log.*`/`logger.*`, и почти все они — в OTP-флоу и в двух exception handler'ах. В самых важных для денег и безопасности местах (вебхук bePaid, reconcile, выплаты, модерация, вход админа, бан подборщика, вызовы bePaid/S3/av.by) логов либо нет вообще, либо есть одна строка на ветку ошибки.

Чем это грозит на практике:
- Покупатель пишет «деньги списались, отчёта нет» — в логах нет ни одной строки с его `purchaseId`: ни «вебхук пришёл», ни «вебхук проигнорирован как дубликат», ни «purchase не найден».
- Админ удалил отчёт или забанил подборщика — узнать, кто и когда это сделал, можно только для модерации (таблица `moderation_log`). Для бана/верификации подборщика `adminId` передаётся в сервис, но **нигде не используется** (`InspectorServiceImpl.java:83`, `:98`), поэтому лог — единственное место, где этот след может остаться.
- Нет `traceId`: нельзя связать 500-ку, которую видит фронт, со стектрейсом в логе.

Этот план описывает, **что** логировать, **на каком уровне**, **какие поля** и **почему**. Код в плане — короткие сниппеты, которые показывают идею. Полную реализацию пишешь сам, шаг за шагом (см. «Порядок реализации» в конце).

---

## Текущее состояние (инвентаризация)

### Где логи есть

| Файл:строка | Уровень | Что | Оценка |
|---|---|---|---|
| `auth/OtpService.java:55` | INFO | `OTP created: id, destination, channel` | полезно, но `destination` (телефон/email) открытым текстом |
| `auth/OtpRateLimiter.java:43,55,62` | INFO | создание/сброс/превышение лимита, `destination` | :43 и :55 — шум (DEBUG); :62 — WARN; телефон открытым текстом |
| `notification/impl/NotificationSender.java:23,27,30` | INFO/ERROR | отправка OTP (async) | ок по смыслу, телефон открытым текстом |
| `notification/impl/NotificationSender.java:36` | INFO | **`>>> Sending OTP to {} via {}: {}` — сам OTP-код** | **нарушение безопасности**, см. гочу №1 |
| `notification/impl/NotificationSender.java:42` | INFO | полный текст уведомления + адрес | утечка (гоча №2) |
| `config/OtpExecutorConfig.java:23` | ERROR | очередь OTP переполнена | ок |
| `inspector/TelegramAuthFilter.java:56` | DEBUG | отклонён `X-Telegram-Data` | уровень ок, но нет IP/пути/причины кодом |
| `auth/JwtAuthFilter.java:62` | DEBUG | отклонён access token | не различает «просто истёк» и «подделан» |
| `inspector/service/impl/MediaServiceImpl.java:102` | ERROR | ошибка S3 при confirm | **теряется стектрейс** — передан `e.getMessage()`, а не `e` |
| `purchase/service/impl/PurchaseServiceImpl.java:138` | ERROR | невалидный `trackingId` | вход от внешней системы — это WARN, не ERROR |
| `purchase/service/impl/PurchaseServiceImpl.java:160` | INFO | вебхук с неизвестным статусом | ок, но нет `purchaseId`/`uid` |
| `purchase/service/impl/PurchaseServiceImpl.java:220` | WARN | непарсящееся тело вебхука | в `e.getMessage()` Jackson может положить кусок тела |
| `purchase/service/impl/PurchaseServiceImpl.java:234` | ERROR | purchase ссылается на несуществующий отчёт | ок |
| `shared/exception/GlobalExceptionHandler.java:41` | WARN | любая `AppException` | один уровень на всё — и на 404, и на 502 от bePaid |
| `shared/exception/ValidationExceptionHandler.java:28` | ERROR | catch-all, со стектрейсом | ок (но без `traceId`) |
| `shared/exception/ValidationExceptionHandler.java:50` | ERROR | ошибка валидации | уровень завышен + утечка значений (гоча №3) |

### Где логов нет совсем

`BePaidClient`, `BePaidReconcileService`, `PayoutBatchScheduler`, `PayoutServiceImpl`, `BePaidWebhookController`, `ModerationServiceImpl`, `InspectorServiceImpl`, `AdminAuthServiceImpl`, `JwtServiceImpl`, `IdempotencyServiceImpl`, `AvByParser`, `CarServiceImpl`, `ReportServiceImpl`, `TelegramInitDataValidator`, все контроллеры, `SecurityConfig` (обработчики 401/403).

### Стиль — смешаны два подхода

- **Lombok `@Slf4j`** (поле `log`, static): `ValidationExceptionHandler`, `GlobalExceptionHandler`.
- **Ручной `LoggerFactory.getLogger`**:
  - `private static final Logger log`: `JwtAuthFilter.java:24`, `TelegramAuthFilter.java:22`;
  - `private static final Logger logger`: `OtpExecutorConfig.java:12`;
  - `private final Logger logger` (**не static**, создаётся на каждый инстанс): `OtpService.java:28`, `OtpRateLimiter.java:23`, `MediaServiceImpl.java:28`, `NotificationSender.java:13`, `PurchaseServiceImpl.java:39`.
- В `GlobalExceptionHandler` **оба сразу**: `@Slf4j` (строка 17) и ручное поле `logger` (строка 21), которое нигде не используется.

---

## Гочи, найденные при разборе текущего кода

1. **OTP-код пишется в лог открытым текстом.** `notification/impl/NotificationSender.java:36`:
   ```java
   logger.info(">>> Sending OTP to {} via {}: {}", destination, channel, code);
   ```
   Это INFO, то есть попадёт в прод-лог. Любой, у кого есть доступ к логам (девопс, сервис сбора логов, бэкап), может войти под любым покупателем: телефон и код стоят в одной строке. Понятно, откуда это взялось: пока нет SMS-провайдера, код нужно где-то увидеть при локальной разработке. **Решение №7:** убрать код из `send(...)` совсем; для локальной разработки — отдельный `@Profile("local")` бин `LoggingNotificationSender`, либо логировать код на DEBUG **только** в `local` профиле. В прод-профиле этой строки быть не должно ни на каком уровне.

2. **`notify(...)` пишет полный текст уведомления** (`NotificationSender.java:42`). Сейчас там безобидные тексты, но по `PLAN_REPORT_VIEW.md` (решение №4) в текст письма после оплаты попадёт ссылка `.../reports/view?token=<rawToken>`. Сырой токен доступа к отчёту — это и есть доступ к купленному отчёту, в БД хранится только его SHA-256. Если логировать текст письма, лог становится местом, где сырые токены лежат открытым текстом. **Решение:** логировать тип уведомления и длину, а не текст (см. раздел «Безопасность логов»).

3. **`ValidationExceptionHandler.java:50` пишет `ex.getMessage()` от `MethodArgumentNotValidException`.** Сообщение этого исключения содержит `rejected value [...]` для каждого поля. Значит, в лог попадут:
   - телефон из `SendOtpRequest.phoneNumber`, если он не прошёл `@Pattern`;
   - OTP-попытка из `VerifyOtpRequest.otp`, если она не 6 символов;
   - email из `RegisterInspectorRequest`, `CreateReportRequestDto`.

   К тому же уровень ERROR для 400 неверный: ошибка клиента — не авария сервера, и алерт на ERROR будет срабатывать от каждого кривого запроса. **Решение:** WARN (или INFO), логировать только `field` + `code` (`fe.getField()`, `fe.getCode()`), без `rejectedValue`.

4. **`@Scheduled` в проекте не работают: `@EnableScheduling` нигде нет.** В `Application.java` стоит только `@EnableAsync`. `grep EnableScheduling` по `src` ничего не находит. В итоге `BePaidReconcileService.reconcile()` (`:32`) и `PayoutBatchScheduler.createMonthlyBatches()` (`:26`) в запущенном приложении **не вызываются никогда**. Тесты этого не замечают, потому что вызывают методы напрямую (`PayoutBatchAdminFlowTest.java:82`). Это не баг логирования, но хорошая иллюстрация, зачем нужен лог «job started»: при нём проблема была бы видна в первые 15 минут работы. Исправление (одна аннотация) — отдельное решение, в этот план **не входит**, но его надо принять до шага «Шедулеры».

5. **`BePaidReconcileService.reconcile()` падает целиком из-за одной покупки.** Весь цикл в одной `@Transactional` (`:33`). `bePaidClient.getCheckoutStatus(...)` бросает `AppException` при любой сетевой ошибке. `response.checkout().gatewayResponse().payment()` (`:45`) даст NPE, если bePaid не вернул `gateway_response` (checkout ещё не оплачивали). Одна такая покупка → исключение → откат **всех** уже применённых в этом прогоне оплат. И ничего не залогировано: у `@Scheduled` нет нашего `@RestControllerAdvice`, исключение уйдёт в дефолтный `TaskUtils.LOG_AND_SUPPRESS_ERROR_HANDLER` одной строкой без контекста. В плане логирования — per-item `try/catch` с WARN и итоговым счётчиком ошибок (решение №9). Разнести на отдельные транзакции — отдельная задача.

6. **В вебхуке три «тихих» `return`.** `PurchaseServiceImpl.handleWebhook`:
   - `:125` — тело не распарсилось (WARN есть в `parseBody`, но без `uid`, которого и нет);
   - `:129` — `idempotencyService.claim(uid)` вернул `false`, то есть дубликат: **лога нет**;
   - `:146` — purchase с таким `trackingId` не найден: **лога нет**, хотя это значит «bePaid говорит, что заплатили за покупку, которой у нас нет».

   Во всех трёх случаях контроллер отвечает 200, и bePaid больше не повторит вебхук. Лог — единственный шанс это заметить.

7. **`AppException` не умеет хранить причину (cause).** В `AppException.java` есть только конструкторы `(ErrorCode)` и `(ErrorCode, String)`. Поэтому `BePaidClient.java:50-51`, `:65-66`, `AvByParser.java:38-45` и `MediaServiceImpl.java:96-105` выбрасывают исходное исключение (`RestClientException`, `IOException`, `S3Exception`), и HTTP-статус bePaid, таймаут jsoup, AWS request id теряются. **Решение №8:** добавить конструктор `AppException(ErrorCode, String, Throwable)` и логировать внешнюю ошибку **в месте вызова** (там есть контекст: `purchaseId`, `url`, `s3Key`).

8. **`MediaServiceImpl.confirmUpload` ловит только `S3Exception`** (`:96`). Сетевые ошибки AWS SDK — это `SdkClientException`, у них другая иерархия. Они улетят в catch-all как 500 с формулировкой «unexpected». В лог-плане ловим и их, с уровнем ERROR.

9. **`GlobalExceptionHandler` логирует любую `AppException` на WARN** (`:41`). В итоге `REPORT_NOT_FOUND` (404, обычное дело) и `BEPAID_REQUEST_FAILED` / `PARSER_ERROR` (502) / `UNEXPECTED_ERROR` (500) — один уровень. Алерт по ERROR не сработает на реальную аварию платёжки, а WARN засорён 404-ми. **Решение №6:** уровень зависит от `errorCode.getStatus()`.

10. **`TestNotificationSender` помечен `@Primary`** (`src/test/.../TestNotificationSender.java:16`). Интеграционные тесты **никогда не вызывают** реальный `notification/impl/NotificationSender`. Поэтому тест «OTP-код не попадает в лог» через HTTP-флоу (`AuthFlowTest`) ничего не проверит: утечка живёт именно в `impl`. Тест должен быть unit-тестом на `impl.NotificationSender` (см. раздел «Тесты»).

11. **`logging.level.org.jooq.tools.LoggerListener: DEBUG` в `application-local.yml`.** jOOQ на DEBUG пишет каждый SQL **с подставленными значениями** и первые строки результата. То есть в локальный лог попадут: TOTP-секрет из `UPDATE admins SET totp_secret = '...'` (`AdminAuthServiceImpl.java:69`), `password_hash` и `totp_secret` из `selectFrom(ADMINS)` (`:87`), телефоны и email из `users`. Локально это допустимо (тестовые данные), но это правило должно быть явным: в `application.yml` и в прод-профиле LoggerListener — не ниже `INFO`.

12. **Tomcat access log (`server.tomcat.accesslog.enabled`) использовать нельзя «как есть».** Дефолтный паттерн `%r` пишет строку запроса **с query string**. Для будущего `GET /reports/view?token=...` (`PLAN_REPORT_VIEW.md`) сырой токен окажется в access-логе. К тому же Tomcat access log не видит MDC. **Решение №4:** свой фильтр, который логирует только `request.getRequestURI()` без query.

13. **`@Async("otpTaskExecutor")` теряет MDC.** MDC живёт в `ThreadLocal`, а `sendOtpAsync` работает в потоке `otp-notification-*`. Без `TaskDecorator` строки `Sending OTP notification...` (`NotificationSender.java:23`) придут без `traceId`, и их не связать с запросом `/auth/otp/send`.

14. **Principal у подборщика — это `TelegramUser` (telegram id), а не `inspectors.id`.** `inspectorId` появляется только в контроллере после `inspectorService.findByTelegramId(...)` (`ReportController.java:37` и др.). Поэтому в фильтре в MDC можно положить только `tgUserId`, а `inspectorId` — явным полем в сообщениях сервисов (решение №3).

15. **`sentry.dsn` есть в `application.yml:42`, а зависимости Sentry в `build.gradle` нет.** Конфиг сейчас мёртвый. Не трогаем, но держим в голове: если Sentry подключат, он заберёт ERROR-события из Logback, и тогда правильные уровни (решение №6) станут ещё важнее.

---

## Зафиксированные решения

1. **Один стиль — Lombok `@Slf4j`, поле `log`.** Lombok уже есть (`build.gradle`, `compileOnly`), два класса уже так написаны. `@Slf4j` генерирует `private static final Logger log`, то есть заодно чинит не-static поля. Ручные `LoggerFactory.getLogger` заменить во всех 8 местах из инвентаризации, лишнее поле из `GlobalExceptionHandler.java:21` удалить.

2. **Формат сообщений: английский текст + `key=value` через `{}`.** Так уже написано большинство существующих строк (`id={}`, `destination={}`). Правила:
   - никакой конкатенации строк в сообщении — только плейсхолдеры `{}`;
   - исключение передаётся **последним аргументом без `{}`**, тогда Logback напечатает стектрейс: `log.error("S3 headObject failed: s3Key={}", s3Key, e);`. Сейчас `MediaServiceImpl.java:102` передаёт `e.getMessage()`, и стектрейс теряется;
   - имена полей одинаковые во всём проекте: `purchaseId`, `reportId`, `inspectorId`, `adminId`, `buyerId`, `userId`, `batchId`, `bepaidUid`, `durationMs`, `status`, `errorCode`.

   Необязательно: в SLF4J 2 есть fluent API `log.atInfo().addKeyValue("purchaseId", id).log("Payment applied")`. Встроенный structured logging Spring Boot выводит такие пары отдельными JSON-полями. Для начала хватит `key=value` в тексте.

3. **MDC-ключи:**
   | Ключ | Кто кладёт | Когда |
   |---|---|---|
   | `traceId` | новый `RequestLoggingFilter` | в начале каждого HTTP-запроса |
   | `userId` | `JwtAuthFilter` | успешный JWT с `role=BUYER` |
   | `adminId` | `JwtAuthFilter` | успешный JWT с `role=ADMIN` |
   | `tgUserId` | `TelegramAuthFilter` | успешная валидация initData |
   | `job` | шедулеры | в начале `reconcile()` / `createMonthlyBatches()` |

   `inspectorId` в MDC не кладём (гоча №14), в сервисах пишем его явным полем. Очищает MDC только внешний фильтр, в `finally` (`MDC.clear()`). Tomcat переиспользует потоки: без очистки `userId` одного покупателя «прилипнет» к следующему запросу в этом потоке.

4. **Свой access-лог в том же фильтре, что и `traceId`:** одна строка на запрос — `method`, `path` (`getRequestURI()`, **без** query string), `status`, `durationMs`. Уровень INFO; для `/actuator/**` (если появится) — пропуск. Фильтр — `@Component` c `@Order(Ordered.HIGHEST_PRECEDENCE)`. Так он выполнится раньше `springSecurityFilterChain` (у того order `-100`), и в лог попадут в том числе 401/403, которые Security отдаёт до контроллеров.

5. **`traceId` берётся из входящего `X-Request-Id`, если он есть и похож на id** (например `^[A-Za-z0-9-]{8,64}$`), иначе генерируется `UUID`. Значение возвращается в заголовке ответа `X-Request-Id` и в поле `traceId` каждого `ProblemDetail`. Валидация нужна, чтобы клиент не мог подсунуть в лог перевод строки или 10 КБ мусора (log injection).

6. **Уровень для `AppException` — по HTTP-статусу** (`GlobalExceptionHandler.handleAppException`):
   - `5xx` (`BEPAID_REQUEST_FAILED`, `PARSER_ERROR`, `UNEXPECTED_ERROR`, `OTP_SEND_FAILED`) → ERROR (со стектрейсом, если есть cause — решение №8);
   - `401`/`403` → WARN;
   - прочие `4xx` → INFO (это нормальное поведение API: 404, 409).

7. **OTP-код, сырые токены, JWT, refresh-токены, TOTP-секреты и пароли не логируются никогда, ни на каком уровне.** Телефоны и email — только маскированные (утилита `LogMasks`, см. раздел «Безопасность»). Тело вебхука bePaid не логируется (в нём данные карты).

8. **`AppException` получает конструктор с `cause`.** Внешняя ошибка логируется там, где есть контекст (`BePaidClient`, `AvByParser`, `MediaServiceImpl`), на WARN или ERROR. Потом её оборачивают в `AppException` с `cause`, и `GlobalExceptionHandler` уже не дублирует стектрейс (пишет одну строку, уровень по решению №6).

9. **Шедулеры: лог старта, итога и длительности обязателен; ошибка одного элемента не роняет прогон.** Формат итога — одна строка со счётчиками. По ней видно и «job жив», и «job ничего не нашёл», и «job упал на N элементах».

10. **Внешние вызовы (bePaid, S3, av.by) логируются с `durationMs` и статусом.** Для bePaid — через `ClientHttpRequestInterceptor` в `BePaidConfig` (одно место на все вызовы RestClient). Для S3 и jsoup — вручную вокруг вызова.

11. **Конфигурация — встроенный structured logging Spring Boot 3.4+** (`logging.structured.format.console`), без `logstash-logback-encoder` и без `logback-spring.xml`. Проект на Boot 3.5.7, новой зависимости не нужно. MDC попадает в JSON автоматически. Локально — дефолтный человекочитаемый паттерн плюс `logging.pattern.correlation` для MDC.

---

## Сквозные вещи

### `shared/logging/RequestLoggingFilter.java` — новый

Отвечает за `traceId` в MDC, заголовок `X-Request-Id` и access-лог.

```java
@Slf4j
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class RequestLoggingFilter extends OncePerRequestFilter {

    public static final String TRACE_ID = "traceId";
    private static final String HEADER = "X-Request-Id";
    private static final Pattern VALID_ID = Pattern.compile("^[A-Za-z0-9-]{8,64}$");

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        String traceId = resolveTraceId(request.getHeader(HEADER));
        MDC.put(TRACE_ID, traceId);
        response.setHeader(HEADER, traceId);

        long start = System.nanoTime();
        try {
            chain.doFilter(request, response);
        } finally {
            long durationMs = (System.nanoTime() - start) / 1_000_000;
            log.info("HTTP {} {} status={} durationMs={}",
                    request.getMethod(), request.getRequestURI(), response.getStatus(), durationMs);
            MDC.clear();
        }
    }
    // resolveTraceId: header валиден по VALID_ID → берём его, иначе UUID.randomUUID().toString()
}
```

Почему так:
- `getRequestURI()`, а не `getRequestURL()` + `getQueryString()`: query не логируем (гоча №12).
- Лог в `finally` — чтобы строка была и при исключении. Статус при этом берётся из `response`: для 401 из `authenticationEntryPoint` (`SecurityConfig.java:87`, `sendError`) он уже выставлен.
- `JwtAuthFilter`/`TelegramAuthFilter` **не делать `@Component`**: сейчас они создаются через `new` в `SecurityConfig` (`:37`, `:57`, `:76`). Если сделать их бинами, Boot зарегистрирует их второй раз как обычные servlet-фильтры.
- По желанию, для «медленных» запросов (например > 1000 мс) — WARN вместо INFO.

### MDC пользователя — правки фильтров

`JwtAuthFilter.java`, после `setAuthentication(auth)` (строка 60):
```java
MDC.put("ADMIN".equals(role) ? "adminId" : "userId", userId.toString());
```
В `catch` (строка 61) — разделить причины:
- `ExpiredJwtException` → DEBUG (это нормальный цикл: access живёт 15 минут, `application.yml:21`);
- прочие `JwtException` (подпись, формат) → WARN `Invalid access token: reason={} path={}`, где `reason = e.getClass().getSimpleName()`. Сам токен не логируем.

`TelegramAuthFilter.java`, после строки 54 — `MDC.put("tgUserId", String.valueOf(user.id()));`. В `catch` (строка 56): `TELEGRAM_AUTH_EXPIRED` → DEBUG, `TELEGRAM_AUTH_INVALID` (неверная подпись) → WARN с `errorCode` и путём. `initData` не логируем: там подписанные данные пользователя Telegram.

Очищать MDC в этих фильтрах не нужно: это делает `RequestLoggingFilter` в `finally`, а он снаружи всей цепочки.

### 401 / 403 — `SecurityConfig`

`accessDeniedHandler` (`:81-83`) и `authenticationEntryPoint` (`:86-88`) сейчас молча делают `sendError`. Нужно добавить:
- 403 → WARN `Access denied: path={} principal={}` (например, покупатель с BUYER-токеном ломится в `/admin/**`, это интересно);
- 401 → DEBUG (фронт с протухшим токеном шлёт такие постоянно). Access-лог и так покажет `status=401`.

В `SecurityConfig` сейчас нет логгера: для лямбд понадобится `@Slf4j` на классе.

### `traceId` в `ProblemDetail`

В трёх местах, где собирается `ProblemDetail`:
- `GlobalExceptionHandler.java:37-39`,
- `ValidationExceptionHandler.java:37-39` (catch-all),
- `ValidationExceptionHandler.java:52-56` (валидация),

добавить `problemDetail.setProperty("traceId", MDC.get(RequestLoggingFilter.TRACE_ID));`. Чтобы не копировать строку трижды — маленький статический хелпер (например `ProblemDetails.withTraceId(pd)`). Остальные стандартные исключения Spring MVC (`HttpMessageNotReadableException` и т.п.) идут через `ResponseEntityExceptionHandler.handleExceptionInternal`. Его можно переопределить в `ValidationExceptionHandler` и добавить `traceId` туда же: одно место на все встроенные ошибки.

Зачем: пользователь присылает скриншот ошибки с `traceId`, и по нему в логе сразу находятся access-строка, бизнес-логи запроса и стектрейс.

### Catch-all — `ValidationExceptionHandler.handleGenericException`

Уже логирует ERROR со стектрейсом (`:28`), это правильно. Что поправить:
- `traceId` в теле ответа (выше);
- в сообщении добавить метод (`request.getMethod()`): `Unhandled exception: method={} path={}`;
- `ex.getMessage()` дублировать не нужно: он есть в первой строке стектрейса.

### `@Async` — проброс MDC (`config/OtpExecutorConfig.java`)

```java
executor.setTaskDecorator(runnable -> {
    Map<String, String> context = MDC.getCopyOfContextMap();
    return () -> {
        if (context != null) MDC.setContextMap(context);
        try { runnable.run(); } finally { MDC.clear(); }
    };
});
```
Строка — до `executor.initialize()` (`:30`). Копия берётся в потоке запроса, в момент постановки задачи. Восстанавливается в потоке пула.

### Шедулеры — MDC `job`

У `@Scheduled`-потока нет HTTP-запроса, значит нет и `traceId`. В начале метода: `MDC.put("job", "bepaid-reconcile"); MDC.put(TRACE_ID, UUID.randomUUID().toString());`, в `finally` — `MDC.clear()`. Так все строки одного прогона связаны.

---

## Точки логирования по модулям

Легенда уровней:
- **ERROR** — нужен человек, деньги или данные под угрозой, авария внешней системы;
- **WARN** — подозрительно или отклонено, система справилась;
- **INFO** — бизнес-событие, которое захочется найти через месяц;
- **DEBUG** — детали для отладки, в проде выключено.

### 1. Платежи — `purchase/service/impl/PurchaseServiceImpl.java` (приоритет №1)

| Где | Уровень | Сообщение / поля |
|---|---|---|
| `initiatePurchase`, после insert (`:93`) | INFO | `Purchase created: purchaseId, buyerId, reportId, amountByn` |
| `initiatePurchase`, `catch (AppException)` (`:101-106`) | WARN | `Checkout creation failed, purchase marked failed: purchaseId, reportId`. Причина уже залогирована в `BePaidClient` |
| `initiatePurchase`, после сохранения токена (`:112`) | INFO | `Checkout created: purchaseId`. Checkout-токен целиком не логировать, он открывает страницу оплаты; если нужен — последние 6 символов |
| `handleWebhook`, `booleanVerifyBasicAuth` не прошёл (`:211-212`) | WARN | `bePaid webhook rejected: invalid signature, remoteAddr`. Сам заголовок `Authorization` не логировать (там `shopId:secretKey` в base64) |
| `handleWebhook`, после парсинга (`:123`) | INFO | `bePaid webhook received: bepaidUid, status, trackingId, amount, currency`. Это поля нашего `BePaidWebhookPayload` без данных карты |
| `:129`, дубликат | INFO | `bePaid webhook duplicate ignored: bepaidUid` |
| `:138`, невалидный `trackingId` | **WARN** (сейчас ERROR) | `bepaidUid, trackingId`. Значение пришло извне: обрезать до ~64 символов |
| `:146`, purchase не найден | **ERROR** | `bePaid webhook for unknown purchase: bepaidUid, trackingId, status, amount`. Деньги могли прийти за несуществующую покупку, нужен человек |
| `:153`, перед `applySuccessfulPayment` | — | лог внутри метода, см. ниже |
| `:155-158`, failed/expired | INFO | `Purchase marked failed: purchaseId, bepaidUid, bepaidStatus, previousStatus` |
| `:160`, неизвестный статус | INFO → оставить, добавить `purchaseId, bepaidUid` | |
| `parseBody`, `:220` | WARN | `Unparseable bePaid webhook: bodyLength, error=e.getClass().getSimpleName(), line/column` из `JsonProcessingException.getLocation()`. **Не** `e.getMessage()`: Jackson кладёт туда фрагмент тела (`Unrecognized token '...'`) |
| `applySuccessfulPayment`, после update (`:242`) | INFO | `Payment applied: purchaseId, reportId, buyerId, inspectorId, amountByn, previousStatus` |
| `applySuccessfulPayment`, если `previousStatus` не `pending` | WARN | `Payment applied to purchase in unexpected status: purchaseId, previousStatus`. Например, `failed` → `paid` после позднего вебхука |
| сверка суммы: `payload.transaction().amount()` vs `purchase.getAmountByn()` | WARN при расхождении | `purchaseId, expected, actual`. Сейчас сумма вебхука не сверяется совсем, лог — минимальная страховка |
| `:253`, `email == null` | INFO | `Buyer has no email, access link not sent: purchaseId, buyerId`. Покупатель по SMS не получит ссылку — это надо видеть |
| `createAccessToken` (`:258`) | DEBUG | `Access token created: purchaseId, expiresAt`. **Никогда** не `rawToken` |

Нюанс про транзакцию: `handleWebhook` — `@Transactional`. Строка `Payment applied` пишется до коммита. Если коммит упадёт, лог «соврёт». Для учебного проекта достаточно формулировки и того, что откат породит ERROR из catch-all со своим `traceId`. Строгий вариант — `TransactionSynchronizationManager.registerSynchronization(... afterCommit ...)`: это на потом.

### 2. bePaid-клиент — `purchase/bepaid/BePaidClient.java` + `config/BePaidConfig.java`

**Общий interceptor** в `BePaidConfig.java:13-19`, `.requestInterceptor(...)` рядом с `BasicAuthenticationInterceptor`:
```java
.requestInterceptor((request, body, execution) -> {
    long start = System.nanoTime();
    try {
        ClientHttpResponse response = execution.execute(request, body);
        log.info("bePaid call: method={} path={} status={} durationMs={}",
                request.getMethod(), request.getURI().getPath(),
                response.getStatusCode().value(), elapsedMs(start));
        return response;
    } catch (IOException e) {
        log.error("bePaid call failed: method={} path={} durationMs={}",
                request.getMethod(), request.getURI().getPath(), elapsedMs(start), e);
        throw e;
    }
})
```
- Только `getPath()`: в `GET /ctp/api/checkouts/{token}` токен стоит в пути. Если это смущает — заменить сегмент на `{token}` вручную.
- Заголовки не логировать: в них Basic-авторизация магазина.
- Тело не логировать: запрос содержит описание и сумму (не секрет, но лишнее), ответ — токен и URL оплаты.

**В самом `BePaidClient`:**
| Где | Уровень | Поля |
|---|---|---|
| `createCheckout`, `catch` (`:50`) | ERROR | `purchaseId, amountByn`, HTTP-статус (если `e instanceof RestClientResponseException r` → `r.getStatusCode()`, начало `r.getResponseBodyAsString()` до ~500 символов: тело ошибки bePaid не содержит карт), `e` как cause |
| `getCheckoutStatus`, `catch` (`:65`) | WARN | статус и `e`. Уровень WARN: reconcile повторит через 15 минут; ERROR решает сам reconcile по итогам |

И выбрасывать `new AppException(ErrorCode.BEPAID_REQUEST_FAILED, "...", e)` (решение №8).

### 3. Reconcile — `purchase/BePaidReconcileService.java`

```java
public void reconcile() {
    MDC.put("job", "bepaid-reconcile");
    long start = System.nanoTime();
    int paid = 0, failed = 0, stillPending = 0, errors = 0;
    try {
        List<PurchasesRecord> purchases = ...;               // :35-39
        log.info("Reconcile started: candidates={}", purchases.size());
        for (PurchasesRecord purchase : purchases) {
            try {
                // ... существующая логика, в ветках — счётчики + логи ниже
            } catch (RuntimeException e) {
                errors++;
                log.warn("Reconcile failed for purchase: purchaseId={}", purchase.getId(), e);
            }
        }
    } finally {
        log.info("Reconcile finished: paid={} failed={} stillPending={} errors={} durationMs={}",
                paid, failed, stillPending, errors, elapsedMs(start));
        MDC.clear();
    }
}
```

| Где | Уровень | Поля |
|---|---|---|
| перед `getCheckoutStatus` (`:43`) | DEBUG | `purchaseId, createdAt` |
| `gatewayResponse()`/`payment()` == null (`:45`, сейчас NPE) | WARN | `purchaseId`: bePaid не вернул платёж, пропускаем (гоча №5) |
| `:47`, successful + claim true | INFO | `Reconcile applied payment: purchaseId, bepaidUid` |
| `:47`, successful, но claim false | DEBUG | `already applied by webhook: purchaseId, bepaidUid` |
| `:50-55`, failed/expired | INFO | `Reconcile marked purchase failed: purchaseId, bepaidStatus` |
| прочие статусы | DEBUG | `still pending: purchaseId, bepaidStatus` |
| итог при `errors > 0` | WARN вместо INFO | если все кандидаты упали (bePaid лежит) — ERROR |

Про `try/catch` внутри `@Transactional`: если исключение пойман, транзакция не помечается rollback-only (кроме исключений, прошедших через другой `@Transactional`-прокси — например, `purchaseService.applySuccessfulPayment`; но он не `@Transactional`). Есть подвох PostgreSQL: если упал именно SQL-запрос, вся транзакция переходит в состояние `current transaction is aborted`, и все следующие запросы цикла тоже будут падать. Поэтому per-item `catch` полноценно помогает от ошибок bePaid и NPE, но не от ошибок БД. Для них нужны отдельные транзакции на каждую покупку — это вне этого плана. Ещё важно: `catch` меняет поведение, а не только логи — раньше одна ошибка откатывала всё. Если это пугает, на первом шаге можно поставить только логи старта и итога и оставить поведение как есть.

### 4. Выплаты — `purchase/PayoutBatchScheduler.java`, `purchase/service/impl/PayoutServiceImpl.java`

| Где | Уровень | Поля |
|---|---|---|
| `createMonthlyBatches`, начало (`:28`) | INFO | `Payout batching started: periodStart, periodEnd, inspectors=listInspectors.size()` |
| после insert батча (`:58`) | INFO | `Payout batch created: batchId, inspectorId, payoutsCount=ids.size(), amountByn` |
| `inspectorEmail == null` (`:65-70`) | WARN | `Inspector has no email, batch notification skipped: inspectorId, batchId`. Сейчас `notify` вызывается с `null` |
| конец / `finally` | INFO | `Payout batching finished: batches, totalAmountByn, durationMs` |
| исключение | ERROR | весь прогон откатится (одна `@Transactional`, `:27`), это надо видеть явно |
| `PayoutServiceImpl.createPayout` (`:27`) | INFO | `Payout accrued: purchaseId, inspectorId, grossAmountByn, netAmountByn` |
| `PayoutServiceImpl.markAsPaid`, успех (`:44`) | INFO | `Payout batch marked paid: batchId, adminId`. Это действие админа с деньгами, аудит обязателен |
| `markAsPaid`, 0 строк (`:46`) | — | уже будет WARN/INFO из `GlobalExceptionHandler` (`PAYOUT_NOT_FOUND`); можно DEBUG с `batchId` |

### 5. Модерация — `admin/service/impl/ModerationServiceImpl.java` (приоритет №2)

Таблица `moderation_log` — это бизнес-аудит, и она уже есть (`logDecision`, `:160`). Лог приложения её не заменяет, но нужен для связки с запросом (`traceId`) и для случаев, когда транзакция откатилась и запись в таблицу не попала.

| Где | Уровень | Поля |
|---|---|---|
| `approve`, после update (`:74`) | INFO | `Report approved: reportId, adminId, inspectorId, carId, versionNo` |
| `approve`, рассылка по `REPORT_REQUESTS` (`:81-86`) | INFO | `Report request notifications sent: reportId, carId, count`. Email-адреса не перечислять |
| `requestRevision` (`:97`) | INFO | `Report sent to revision: reportId, adminId, inspectorId, reasonLength`. Сам текст причины — это текст админа, не ПДн; можно DEBUG, обрезанный до ~200 символов |
| `delete` (`:113`) | INFO | `Report deleted: reportId, adminId, inspectorId, previousStatus, reasonLength`. Удаление — самое чувствительное действие модерации |
| `getInspectorEmail` вернул `null` (`:153-157`) | WARN | `Inspector email missing, notification skipped: reportId, inspectorId` |
| `requirePendingReview` / `requireNotDeleted` бросают исключения | — | достаточно `GlobalExceptionHandler` (INFO, 409), отдельный лог не нужен |

### 6. Подборщики (админ-действия и Telegram) — `inspector/**`

| Файл:строка | Уровень | Поля |
|---|---|---|
| `InspectorServiceImpl.register`, успех (`:66`) | INFO | `Inspector registered: inspectorId, tgUserId`. **Без** `fullName`/`phone`/`email` |
| `register`, конфликт (`:66`, orElseThrow) | INFO | через handler (409) |
| `verifyInspector` (`:89`) | INFO | `Inspector verified: inspectorId, adminId`. `adminId` сейчас нигде не сохраняется, лог — единственный след |
| `banInspector` (`:104`) | **WARN** | `Inspector banned: inspectorId, adminId, previousStatus, reasonLength`. WARN, потому что бан — событие безопасности; по нему удобно фильтровать |
| `InspectorController.java:48`, попытка забаненного создать отчёт | WARN | `Banned inspector attempted to create report: inspectorId, tgUserId` |
| `TelegramInitDataValidator` | — | не логируем внутри: исключение с `ErrorCode` уходит в `TelegramAuthFilter`, где и лог (см. «Сквозные вещи») |

### 7. Авторизация покупателей — `auth/OtpService.java`, `auth/OtpRateLimiter.java`, `auth/service/impl/JwtServiceImpl.java`

| Файл:строка | Уровень | Поля |
|---|---|---|
| `OtpService.java:55` | INFO (оставить) | `otpId, channel, destination=LogMasks.destination(...)`. Замаскировать |
| `OtpService.verifyOtp`, `otp == null` (`:70`) | INFO | `OTP verify: no active code, channel, destination(masked)` |
| `:74`, попытки исчерпаны | WARN | `OTP verify: attempts exhausted, otpId, destination(masked)` |
| `:78-84`, неверный код | WARN | `OTP verify: invalid code, otpId, attempt=otp.getAttempts()+1, max=MAX_ATTEMPTS`. Введённый код не логировать |
| `:92-94`, успех | INFO | `Buyer authenticated: userId, channel` |
| `OtpRateLimiter.java:43`, `:55` | **DEBUG** (сейчас INFO) | маскированный `destination`. Это рутина, в проде шум |
| `OtpRateLimiter.java:62` | **WARN** (сейчас INFO) | `OTP rate limit exceeded: channel, destination(masked), sendCount`. Признак перебора/спама SMS за наш счёт |
| `JwtServiceImpl.rotateRefreshToken`, `token == null` (`:104`) | WARN | `Refresh token rejected (unknown, expired or revoked)`. Токен и его хэш не логировать. Повторное использование отозванного refresh — классический признак кражи токена; сейчас его не отличить от просроченного, это отдельная задача |
| `rotateRefreshToken`, успех (`:120`) | DEBUG | `Refresh token rotated: userId` |

### 8. Авторизация админов — `auth/service/impl/AdminAuthServiceImpl.java` (приоритет №2)

| Где | Уровень | Поля |
|---|---|---|
| `requireAdminByCredentials`, неудача (`:90-91`) | WARN | `Admin login failed: reason=bad_credentials, email=LogMasks.email(email), remoteAddr`. Во внутреннем логе можно различить `unknown_email` / `bad_password`, но наружу ответ одинаковый (как сейчас) |
| `login`, TOTP не настроен (`:46`) | WARN | `adminId` |
| `login`, TOTP неверный (`:50`) | WARN | `Admin login failed: reason=bad_totp, adminId`. Пароль верный, а TOTP нет — самый подозрительный случай |
| `login`, успех (`:57`) | INFO | `Admin logged in: adminId, tokenTtlMinutes` |
| `setupTotp`, успех (`:69`) | INFO | `Admin TOTP configured: adminId`. **Никогда** `secret` и `otpauth://` URI (`buildOtpAuthUri`, в нём тоже секрет) |
| `setupTotp`, уже настроен (`:64`) | WARN | `adminId`: повторная попытка настроить TOTP — подозрительно |

`remoteAddr` сервисы не знают. Проще всего положить `clientIp` в MDC в `RequestLoggingFilter` (`request.getRemoteAddr()`; за reverse proxy — `server.forward-headers-strategy: native`, иначе там будет IP прокси).

### 9. Медиа / S3 — `inspector/service/impl/MediaServiceImpl.java`

| Где | Уровень | Поля |
|---|---|---|
| `generatePresignateUrl`, неразрешённый тип (`:55`) | INFO | `reportId, contentType`. Через handler достаточно, можно не дублировать |
| `generatePresignateUrl`, успех (`:72`) | DEBUG | `Presigned PUT issued: reportId, sectionId, s3Key, contentType, ttlMinutes`. **Не** `uploadUrl`: в presigned URL лежит подпись, то есть временный доступ на запись |
| `confirmUpload`, вокруг `headObject` (`:84`) | DEBUG | `S3 headObject: s3Key, durationMs` |
| `confirmUpload`, успех (`:94`) | INFO | `Media confirmed: reportId, sectionId, kind, status, s3Key` |
| `S3Exception` 404 (`:97`) | WARN | `Media confirm for missing object: reportId, s3Key`. Клиент говорит «загрузил», а файла нет |
| прочий `S3Exception` (`:102`) | ERROR | `s3Key, statusCode=e.statusCode(), awsErrorCode=e.awsErrorDetails().errorCode(), awsRequestId=e.requestId()`, **`e` последним аргументом** (сейчас `e.getMessage()`) |
| `SdkClientException` (сейчас не ловится, гоча №8) | ERROR | `s3Key`, `e`: S3 недоступен |

### 10. av.by — `car/AvByParser.java`, `car/service/impl/CarServiceImpl.java`

| Где | Уровень | Поля |
|---|---|---|
| `parse`, успех (`:37`) | INFO | `av.by parsed: url, durationMs, make, model, year, hasVin=vin != null` |
| `HttpStatusException` 404 (`:39`) | INFO | `av.by listing not found: url, durationMs` |
| `HttpStatusException` прочее (`:42`) | WARN | `av.by HTTP error: url, status=e.getStatusCode(), durationMs`. 403/429 означают, что нас начали блокировать |
| `IOException` (`:43`) | WARN | `av.by request failed: url, durationMs`, `e` (таймаут `TIMEOUT_MS=10_000`, DNS) |
| `extractMake`/`extractModel` не нашли элемент (`:61`, `:83`) | **WARN** | `av.by layout changed? field=make/model, selector, url`. Самый ценный лог модуля: av.by молча меняет вёрстку, и без него `PARSER_ERROR` ничего не объясняет |
| `extractVin`/`extractYear` вернули `null` (`:68`, `:92`) | DEBUG | `field, url` |
| `CarServiceImpl.findOrCreateByUrl`, найдено в БД (`:34`) | DEBUG | `carId, url` |
| после insert (`:52`) | INFO | `Car created from av.by: carId, url, vin` |
| гонка, `inserted` пуст (`:55`) | DEBUG | `url` |
| `createReportRequest` (`:80`) | INFO | `Report request created: requestId, carId, buyerId`. Без email |

URL объявления av.by — публичные данные, их можно логировать целиком.

### 11. Отчёты подборщика — `car/service/impl/ReportServiceImpl.java`

| Где | Уровень | Поля |
|---|---|---|
| `createReport` (`:50`) | INFO | `Report created: reportId, inspectorId, carId, sections=sectionKeys.length` |
| `submitForModeration`, три разных `REPORT_INCOMPLETE` (`:168`, `:180`, `:184`) | INFO | `Report submit rejected: reportId, reason=sections_incomplete / no_video / no_conclusion_or_price` (+ `incompleteSections=incomplete.size()` для первой). Клиент получает один код на три причины; поддержке нужна конкретная |
| `submitForModeration`, успех (`:188`) | INFO | `Report submitted for moderation: reportId, inspectorId, versionNo` |
| `updateSection` / `updatePaintMeasurements` / `updateConclusion` | DEBUG | `reportId, sectionId, inspectorId, itemsCount`. Текст заключения не логировать |
| `requireOwnedReport`, чужой отчёт (`:311`) | WARN | `Report access denied: reportId, inspectorId, ownerId`. Попытка трогать чужой отчёт |

### 12. Прочее

| Где | Уровень | Что |
|---|---|---|
| `IdempotencyServiceImpl.claim` (`:18`) | DEBUG | `key, claimed`. Лог «дубликат» — на стороне вызывающего (вебхук/reconcile), там есть контекст |
| `NotificationSender.sendOtpAsync` (`:23`, `:27`) | INFO | оставить, `destination` замаскировать |
| `NotificationSender.notify` (`:42`) | INFO | `Notification queued: channel, destination(masked), length=message.length()`, **без текста** (гоча №2) |
| Старт приложения | INFO | `ApplicationReadyEvent`-listener: активные профили, `bepaid.test-mode`, `s3.endpoint`, `app.base-url`. Без секретов (`secret-key`, `bot-token`, `jwt.secret`). Это заодно место, где стоит заметить отсутствие `@EnableScheduling` (гоча №4) |
| Контроллеры | — | отдельные логи не нужны: access-лог + сервисы покрывают. Не логировать `@RequestBody` целиком ни в одном контроллере |

---

## Безопасность логов

### Что не логируем никогда (ни на каком уровне, ни в каком профиле, кроме явно оговорённого local-only)

| Данные | Где живут в коде | Нарушение сейчас |
|---|---|---|
| OTP-код | `OtpService.java:44`, `NotificationSender.send` | **да — `NotificationSender.java:36`** |
| Введённый пользователем OTP | `VerifyOtpRequest.otp` | **да — косвенно, через `ValidationExceptionHandler.java:50`** при неверной длине |
| JWT access-токен | `JwtAuthFilter.java:46`, `AuthResponse`, `AdminAuthResponse` | нет (логируется только `e.getMessage()` парсера — там нет токена) |
| Refresh-токен и его хэш | `JwtServiceImpl.java:81`, `RefreshRequest` | нет |
| Сырой токен доступа к отчёту | `PurchaseServiceImpl.java:259` | пока нет. **Станет да** после Блока 12, если `notify` продолжит логировать текст (гоча №2) |
| TOTP-секрет, `otpauth://` URI, TOTP-код | `AdminAuthServiceImpl.java:68-71`, `AdminLoginRequest.totpCode` | нет в нашем коде; **да — через jOOQ DEBUG в `local`** (гоча №11) |
| Пароль админа, `password_hash` | `AdminLoginRequest`, `ADMINS` | через jOOQ DEBUG `Fetched result` в `local` |
| Заголовок `Authorization` (Bearer / Basic вебхука / Basic к bePaid) | фильтры, `PurchaseServiceImpl.java:196`, `BePaidConfig.java:15` | нет |
| `X-Telegram-Data` (initData) | `TelegramAuthFilter.java:37` | нет |
| Тело вебхука bePaid (данные карты: `credit_card.last_4/first_1/holder/token`, email и IP плательщика) | `BePaidWebhookController.java:17` (`rawBody`) | нет, но `e.getMessage()` Jackson в `:220` может дать фрагмент |
| Presigned URL (PUT и будущий GET) | `MediaServiceImpl.java:70` | нет |
| Секреты конфигурации | `application.yml` (`jwt.secret`, `bepaid.secret-key`, `s3.secret-key`, `telegram.bot-token`) | нет |
| Query string запросов | будущий `/reports/view?token=` | нет access-лога вообще; не включать Tomcat access log (гоча №12) |

### Что логируем только маскированным

Телефоны, email (покупателей, подборщиков, админов), ФИО подборщика — только в маскированном виде или никак. Сейчас открытым текстом: `OtpService.java:55`, `OtpRateLimiter.java:43,55,62`, `NotificationSender.java:23,36,42`, плюс `ValidationExceptionHandler.java:50`.

Утилита `shared/logging/LogMasks.java` (новая, чистые статические методы — легко покрыть unit-тестом):
```java
public final class LogMasks {
    // "+375291234567" -> "+375*****4567"
    public static String phone(String phone) { ... }
    // "ivan.petrov@mail.by" -> "i***@mail.by"
    public static String email(String email) { ... }
    // по Channel или по наличию '@'
    public static String destination(String destination) { ... }
}
```
`null` и слишком короткие строки обрабатывать без исключений: утилита логирования не должна ронять бизнес-код.

Почему маскировать, а не выкидывать: поддержке нужно сопоставить «у меня не приходит SMS на номер …4567» с логом, а полный номер для этого не нужен.

### Log injection

Значения, пришедшие снаружи (`trackingId` из вебхука, `X-Request-Id`, URL av.by, `fileName` в `s3Key`), могут содержать `\n`, и тогда в человекочитаемом логе появится поддельная строка. JSON-формат в проде экранирует это сам. Для текстового формата — обрезать длину и не логировать произвольный пользовательский ввод на INFO без необходимости.

---

## Конфигурация

### `application.yml` — базовые уровни (добавить блок)

```yaml
logging:
  level:
    root: INFO
    by.marketplace: INFO
    org.springframework.security: WARN
    org.jooq.tools.LoggerListener: INFO       # никогда не DEBUG вне local (гоча №11)
    org.jooq.Constants: WARN                  # убрать баннер jOOQ
    software.amazon.awssdk: WARN
    software.amazon.awssdk.request: WARN      # на DEBUG пишет запросы к S3
  pattern:
    # дефолтный паттерн Boot + MDC; работает без logback-spring.xml
    correlation: "[%X{traceId:-}] [%X{userId:-}%X{adminId:-}%X{tgUserId:-}%X{job:-}] "
```

`logging.pattern.correlation` (Boot 3.2+) — это кусок, который Boot вставляет в свой дефолтный консольный паттерн. Так MDC виден локально без собственного `logback-spring.xml`.

### `application-local.yml` — оставить DEBUG для своего пакета

`by.marketplace: DEBUG` уже есть. `org.jooq.tools.LoggerListener: DEBUG` — оставить, если нужно смотреть SQL, но помнить про гочу №11 (TOTP-секрет и хэши в логе). Лучше закомментировать по умолчанию и включать руками.

### `application-prod.yml` — новый файл, JSON

```yaml
logging:
  structured:
    format:
      console: ecs          # или logstash / gelf — под то, что будет собирать логи
    ecs:
      service:
        name: marketplace
        environment: prod
  level:
    by.marketplace: INFO
```

- Встроенный structured logging (Spring Boot 3.4+) сам кладёт в JSON все MDC-ключи (`traceId`, `userId`, …) и key-value пары fluent API SLF4J. Новых зависимостей не нужно.
- Активировать: `SPRING_PROFILES_ACTIVE=prod` (эта же переменная уже используется в `sentry.environment`, `application.yml:44`).
- Сейчас профиля `prod` в проекте нет. Этот файл — первый его конфиг.

### Альтернатива — `logback-spring.xml` + `logstash-logback-encoder`

Нужна, только если понадобится то, чего нет во встроенном варианте: файловые аппендеры с ротацией, асинхронный аппендер, маскирующий encoder. Скелет:
```xml
<configuration>
    <include resource="org/springframework/boot/logging/logback/defaults.xml"/>
    <springProfile name="!prod">
        <include resource="org/springframework/boot/logging/logback/console-appender.xml"/>
        <root level="INFO"><appender-ref ref="CONSOLE"/></root>
    </springProfile>
    <springProfile name="prod">
        <appender name="JSON" class="ch.qos.logback.core.ConsoleAppender">
            <encoder class="net.logstash.logback.encoder.LogstashEncoder"/>
        </appender>
        <root level="INFO"><appender-ref ref="JSON"/></root>
    </springProfile>
</configuration>
```
Минус: как только появляется `logback-spring.xml`, часть `logging.*`-свойств Boot работает только через `include defaults.xml`, и за конфигом приходится следить руками. Для этого проекта **не выбираем** (решение №11).

---

## Тесты

Spring Boot даёт `OutputCaptureExtension`: она перехватывает `System.out`/`System.err`, куда пишет консольный аппендер Logback. Новых зависимостей не нужно (`spring-boot-starter-test`).

### 1. OTP-код не попадает в лог — unit-тест на `impl.NotificationSender`

Именно unit, без Spring-контекста: в интеграционных тестах работает `@Primary TestNotificationSender`, и реальный класс там не вызывается (гоча №10).

```java
// src/test/java/by/marketplace/notification/NotificationSenderLoggingTest.java
import by.marketplace.notification.impl.NotificationSender;   // именно impl — у интерфейса то же имя

@ExtendWith(OutputCaptureExtension.class)
class NotificationSenderLoggingTest {

    @Test
    void send_doesNotLogOtpCodeOrFullPhone(CapturedOutput output) {
        new NotificationSender().send(Channel.SMS, "+375291234567", "654321");

        assertThat(output)
                .doesNotContain("654321")
                .doesNotContain("291234567");
    }
}
```
Сейчас этот тест **упадёт** (`NotificationSender.java:36`). Так и задумано: сначала пишешь тест, видишь красный, потом чинишь (шаг 2 порядка реализации). Без Spring Logback работает с дефолтной конфигурацией (консоль, DEBUG), поэтому DEBUG-утечки тест тоже поймает.

Такой же тест для `sendOtpAsync(...)` (вызывается синхронно, без Spring `@Async` не работает) и для `notify(...)` с текстом, в котором есть `token=abc`.

### 2. Валидация не пишет значения полей — `@WebMvcTest`

Рядом с `auth/AuthControllerTest.java` (там уже `@WebMvcTest(AuthController.class)`, а `ValidationExceptionHandler` как `@RestControllerAdvice` попадает в слайс):
```java
@ExtendWith(OutputCaptureExtension.class)
// + те же аннотации/моки, что в AuthControllerTest
@Test
void sendOtp_invalidPhone_isNotLogged(CapturedOutput output) throws Exception {
    mockMvc.perform(post("/auth/otp/send")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("{\"phoneNumber\":\"+3752999\"}"))
            .andExpect(status().isBadRequest());

    assertThat(output).doesNotContain("+3752999");
}
```
Сейчас тоже красный (гоча №3).

### 3. `traceId` сквозной (интеграционный, опционально)

В любом `*FlowTest` (`AbstractIntegrationTest`, `RANDOM_PORT`): запрос с заголовком `X-Request-Id: test-trace-12345678` на заведомо 404 (например `GET /admin/reports/{random}` под админом). Проверки:
- заголовок ответа `X-Request-Id` равен отправленному;
- `ProblemDetail.traceId` равен ему же;
- `output` содержит `test-trace-12345678` рядом с `status=404` (access-лог).

### 4. `LogMasks` — обычный unit-тест

Телефон, email, `null`, пустая строка, «короткий» email (`a@b.c`).

Замечание: `OutputCaptureExtension` видит вывод всех потоков. Для `@Async`-кода ассерт может выполниться раньше, чем лог напишется: тогда либо вызывать метод синхронно (как в тесте №1), либо ждать через `Awaitility` (его пока нет в зависимостях — лучше обойтись первым вариантом).

---

## Порядок реализации (чтобы компилировалось на каждом шаге)

0. **(Решение вне плана, до шага 11.)** Добавлять ли `@EnableScheduling` (гоча №4). Без этого логи шедулеров просто никогда не появятся.
1. **Унификация стиля.** Во всех 8 классах из инвентаризации заменить ручные логгеры на `@Slf4j`, переименовать `logger.` → `log.`. Удалить лишнее поле в `GlobalExceptionHandler.java:21`. Чистый рефакторинг, поведение не меняется. `./gradlew compileJava`.
2. **Безопасность — сначала тесты, потом фикс.**
   a. Написать `NotificationSenderLoggingTest` (тест 1) и тест валидации (тест 2), убедиться, что они красные.
   b. `shared/logging/LogMasks.java` + его unit-тест.
   c. Убрать код из `NotificationSender.java:36`; для local-разработки — DEBUG под `@Profile("local")` или отдельный бин. Текст убрать из `:42`. Замаскировать `destination` в `NotificationSender`, `OtpService.java:55`, `OtpRateLimiter`.
   d. `ValidationExceptionHandler.java:50` → WARN, только `field`/`code`.
   e. Тесты 1-2 зелёные.
3. **Конфиг уровней.** Блок `logging` в `application.yml` (с `pattern.correlation`), проверка `application-local.yml`. Только YAML.
4. **`RequestLoggingFilter`** (`traceId` + `X-Request-Id` + access-лог, `clientIp` в MDC). Запустить локально, проверить строки `HTTP GET ... status=... durationMs=...`.
5. **MDC пользователя + 401/403.** Правки `JwtAuthFilter` (MDC + разделение expired/invalid), `TelegramAuthFilter`, `SecurityConfig` (`@Slf4j`, логи в лямбдах handler'ов).
6. **Ошибки.** Конструктор `AppException(ErrorCode, String, Throwable)`. `traceId` в трёх `ProblemDetail`. Уровень по статусу в `GlobalExceptionHandler`, метод в сообщении catch-all. Тест 3.
7. **`TaskDecorator`** в `OtpExecutorConfig`: проверить, что `Sending OTP notification` идёт с тем же `traceId`, что и `/auth/otp/send`.
8. **Платежи:** `PurchaseServiceImpl` (таблица модуля 1), interceptor в `BePaidConfig`, `BePaidClient` с `cause`. Прогнать `PurchaseFlowTest` (вне sandbox).
9. **Аудит действий:** `ModerationServiceImpl`, `InspectorServiceImpl` (verify/ban), `PayoutServiceImpl`, `AdminAuthServiceImpl`, `OtpService.verifyOtp`, `JwtServiceImpl`.
10. **Внешние вызовы:** `MediaServiceImpl` (включая `SdkClientException`), `AvByParser`, `CarServiceImpl`.
11. **Шедулеры:** `BePaidReconcileService` (сначала только старт/итог/длительность, отдельным коммитом — per-item `try/catch`), `PayoutBatchScheduler`. Прогнать `ReconcileFlowTest`, `PayoutBatchFlowTest`, `PayoutBatchAdminFlowTest`.
12. **Остальное:** `ReportServiceImpl`, `InspectorController.java:48`, стартовый лог конфигурации.
13. **`application-prod.yml`** со structured logging. Проверить локально: `SPRING_PROFILES_ACTIVE=prod ./gradlew bootRun` — в консоли JSON с полями `traceId`/`userId`.
14. `./gradlew compileJava compileTestJava` — после каждого шага; `./gradlew test` — вне sandbox-сессии (Testcontainers недоступны).
