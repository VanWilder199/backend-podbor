# Реализация интеграции с UniSender (Блок 4 — Уведомления)

Отправка OTP/SMS/Email через API UniSender. Паттерн 4 файла — по образцу bePaid.

---

## UniSender API — суть

- Базовый URL по региону: `https://api.unisender.com/{region}/api/` (`ru` | `eu` | `en`)
- Аутентификация: query-параметр `api_key`
- Всегда `format=json`
- **HTTP всегда 200** даже при ошибке — ошибка в теле JSON
- Ошибки на двух уровнях:
  - верхний: `{"error": "...", "code": "..."}` — API-ошибка (неверный ключ)
  - по письму (при `error_checking=1`): `errors[]` внутри `result[]`

### `sendSms` (GET)
`phone` (междунар. формат), `sender` (зарегистрир. альфа-имя 3–11 символов), `text` (≤1000).
Успех: `{"result": {"sms_id": ...}}`

### `sendEmail` (GET)
`email`, `sender_name`, `sender_email` (**обязательно подтверждён**), `subject`, `body` (HTML, только содержимое `<body>`), `list_id` (**обязателен**).
С `error_checking=1` ответ — массив:
```json
{"result": [
  {"index":0,"email":"qwe@uio.com","id":"...",
   "errors":[{"code":"unchecked_sender_email","message":"..."}]}
]}
```
`id` отсутствует при неудаче; `errors` — только когда отправка невозможна.

### Лимиты
SMS 300 запросов/мин · Email 60 вызовов/мин + 60 сек на одного получателя · 1000 писем/день (новые аккаунты) · сообщение ≤1 МБ.

---

## Шаг 1. `config/UnisenderProperties.java`

```java
package by.marketplace.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties(prefix = "unisender")
public record UnisenderProperties(
        String apiKey,
        @DefaultValue("ru") String region,
        @DefaultValue("") String smsSender,      // альфа-имя для SMS
        @DefaultValue("") String senderName,     // "От" в поле From
        @DefaultValue("") String senderEmail,    // должен быть подтверждён
        @DefaultValue("") String emailListId     // обязателен для sendEmail
) {
}
```

Дополнить `application.yml`:
```yaml
unisender:
  api-key: ${UNISENDER_API_KEY:}
  region: ${UNISENDER_REGION:ru}
  sms-sender: ${UNISENDER_SMS_SENDER:}
  sender-name: ${UNISENDER_SENDER_NAME:}
  sender-email: ${UNISENDER_SENDER_EMAIL:}
  email-list-id: ${UNISENDER_EMAIL_LIST_ID:}
```

---

## Шаг 2. `config/UnisenderConfig.java`

`defaultUriVariables` подкидывает `apiKey` в каждый запрос — не передаём в каждом методе.

```java
@Slf4j
@Configuration
public class UnisenderConfig {

    @Bean
    public RestClient unisenderRestClient(UnisenderProperties properties) {
        return RestClient.builder()
                .baseUrl("https://api.unisender.com/" + properties.region() + "/api")
                .defaultUriVariables(Map.of("apiKey", properties.apiKey()))
                .requestInterceptor((request, body, execution) -> {
                    long start = System.nanoTime();
                    try {
                        ClientHttpResponse response = execution.execute(request, body);
                        log.info("unisender call: method={} path={} status={} durationMs={}",
                                request.getMethod(), request.getURI().getPath(),
                                response.getStatusCode().value(), (System.nanoTime() - start) / 1_000_000);
                        return response;
                    } catch (IOException e) {
                        log.error("unisender call failed: method={} path={}",
                                request.getMethod(), request.getURI().getPath(), e);
                        throw e;
                    }
                })
                .defaultHeader("Accept", "application/json")
                .build();
    }
}
```

`Content-Type` здесь не нужен — оба метода (`sendSms`, `sendEmail`) делают GET без `.body(...)`, тела запроса нет.

---

## Шаг 3. `notification/UniSenderSmsResponse.java` + `notification/UniSenderResponse.java`

`sendSms` и `sendEmail` возвращают структурно разные `result`: у SMS это объект (`sms_id`), у email с `error_checking=1` — массив. Один общий DTO не опишет обе формы корректно (Jackson упадёт, пытаясь замапить объект в `List`) — поэтому два отдельных файла.

### `UniSenderSmsResponse.java` — под `sendSms`

```java
package by.marketplace.notification;

import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;

public record UniSenderSmsResponse(
        Result result,
        String error,          // API-level error
        String code
) {
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record Result(Long smsId) {}
}
```

### `UniSenderResponse.java` — под `sendEmail`

DTO под `error_checking=1` — массив в `result`, nullable-поля для обоих уровней ошибок.

```java
package by.marketplace.notification;

import java.util.List;

public record UniSenderResponse(
        List<UniSenderResultItem> result,
        String error,          // API-level error
        String code
) {
    public record UniSenderResultItem(
            Integer index,
            String email,
            String id,         // отсутствует при неудаче
            List<UniSenderError> errors   // только когда отправка невозможна
    ) {}

    public record UniSenderError(String code, String message) {}
}
```

---

## Шаг 4. `notification/UniSenderClient.java`

- После `.body(...)` проверяем **оба уровня** ошибок.
- Retry 3× только на 5xx (разделяем `RestClientResponseException` и `RestClientException` — как в `BePaidClient`).

```java
@Slf4j
@Component
public class UniSenderClient {
    private final RestClient restClient;
    private final UnisenderProperties properties;

    public UniSenderClient(RestClient unisenderRestClient, UnisenderProperties properties) {
        this.restClient = unisenderRestClient;
        this.properties = properties;
    }

    public void sendSms(String phone, String text) {
        String uri = "/sendSms?format=json&api_key={apiKey}&phone={phone}&sender={sender}&text={text}";
        UniSenderSmsResponse r = execute(() -> restClient.get()
                .uri(uri, Map.of("phone", phone, "sender", properties.smsSender(), "text", text))
                .retrieve().body(UniSenderSmsResponse.class));
        checkApiError(r.error(), r.code(), "sendSms");
    }

    public void sendEmail(String to, String subject, String htmlBody) {
        String uri = "/sendEmail?format=json&api_key={apiKey}&email={email}&sender_name={senderName}"
                + "&sender_email={senderEmail}&subject={subject}&body={body}&list_id={listId}&error_checking=1";
        UniSenderResponse r = execute(() -> restClient.get()
                .uri(uri, Map.of(
                        "email", to,
                        "senderName", properties.senderName(),
                        "senderEmail", properties.senderEmail(),
                        "subject", subject,
                        "body", htmlBody,
                        "listId", properties.emailListId()))
                .retrieve().body(UniSenderResponse.class));
        checkApiError(r.error(), r.code(), "sendEmail");
        checkResultErrors(r, to);
    }

    private void checkApiError(String error, String code, String op) {
        if (error != null) {
            log.error("unisender {} API error: code={}, message={}", op, code, error);
            throw new AppException(ErrorCode.NOTIFICATION_SEND_FAILED, error);
        }
    }

    private void checkResultErrors(UniSenderResponse r, String to) {
        if (r.result() == null) return;
        r.result().stream()
                .flatMap(item -> item.errors() == null ? Stream.empty() : item.errors().stream())
                .forEach(err -> log.error("unisender sendEmail error for {}: code={}, message={}",
                        to, err.code(), err.message()));
        if (r.result().stream().anyMatch(item -> item.errors() != null && !item.errors().isEmpty())) {
            throw new AppException(ErrorCode.NOTIFICATION_SEND_FAILED, "unisender sendEmail failed");
        }
    }

    private <T> T execute(Supplier<T> call) {
        for (int attempt = 1; attempt <= 3; attempt++) {
            try {
                return call.get();
            } catch (RestClientResponseException e) {
                if (e.getStatusCode().is5xxServerError() && attempt < 3) { backoff(attempt); continue; }
                throw new AppException(ErrorCode.NOTIFICATION_SEND_FAILED, "unisender request failed", e);
            } catch (RestClientException e) {
                if (attempt < 3) { backoff(attempt); continue; }
                throw new AppException(ErrorCode.NOTIFICATION_SEND_FAILED, "unisender request failed", e);
            }
        }
        throw new AppException(ErrorCode.NOTIFICATION_SEND_FAILED, "unisender request failed");
    }

    private void backoff(int attempt) {
        try { Thread.sleep(500L * (1L << (attempt - 1))); }
        catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
    }
}
```

---

## Шаг 5. ErrorCode + `NotificationSender`

- В `ErrorCode` добавить `NOTIFICATION_SEND_FAILED`.
- В `notification/impl/NotificationSender.java` заменить TODO-заглушки в `send()` и `notify()`:

```java
@Override
public void send(Channel channel, String destination, String code) {
    switch (channel) {
        case SMS -> uniSenderClient.sendSms(destination, code);
        case EMAIL -> uniSenderClient.sendEmail(destination, "Ваш OTP-код", code);
    }
}

@Override
public void notify(Channel channel, String destination, String message) {
    switch (channel) {
        case SMS -> uniSenderClient.sendSms(destination, message);
        case EMAIL -> uniSenderClient.sendEmail(destination, "Уведомление", message);
    }
}
```

`NotificationSender` уже `@Component` + `@RequiredArgsConstructor` — добавить поля `UniSenderClient`, `TemplateEngine` и `UnisenderProperties`. Не забыть `@ConfigurationPropertiesScan` (или `@EnableConfigurationProperties(UnisenderProperties.class)` на главном классе).

---

## Шаг 6. Шаблоны писем (Thymeleaf)

`sendEmail` API **не использует шаблоны UniSender** — тело HTML передаётся в `body` прямо в запросе. «Шаблон» — наша сторона: мы рендерим HTML через Thymeleaf.

### 6.1. Зависимость в `build.gradle`

```groovy
dependencies {
    ...
    implementation 'org.springframework.boot:spring-boot-starter-thymeleaf'
}
```

### 6.2. Файлы шаблонов в `src/main/resources/templates/email/`

`otp.html`:
```html
<!DOCTYPE html>
<html xmlns:th="http://www.thymeleaf.org">
<body>
<p>Ваш код подтверждения: <b th:text="${code}">000000</b></p>
<p>Никому не сообщайте этот код.</p>
</body>
</html>
```

`report_published.html` (для «отчёт готов», ссылка на просмотр):
```html
<!DOCTYPE html>
<html xmlns:th="http://www.thymeleaf.org">
<body>
<p>Ваш отчёт готов.</p>
<p><a th:href="${viewUrl}" th:text="${viewUrl}">Ссылка</a></p>
</body>
</html>
```

### 6.3. Рендер через `TemplateEngine` в `NotificationSender`

`TemplateEngine` — Spring-бином из стартера, можно инжектить напрямую.

```java
private final TemplateEngine templateEngine;

private String renderOtpHtml(String code) {
    Context ctx = new Context();
    ctx.setVariable("code", code);
    return templateEngine.process("email/otp", ctx);
}

private String renderReportPublishedHtml(String viewUrl) {
    Context ctx = new Context();
    ctx.setVariable("viewUrl", viewUrl);
    return templateEngine.process("email/report_published", ctx);
}
```

И в `send()`/`notify()` для `EMAIL`:
```java
case EMAIL -> uniSenderClient.sendEmail(destination, "Ваш OTP-код", renderOtpHtml(code));
```

### 6.4. Что даёт Thymeleaf
- HTML отделён от Java-кода (файлы в `resources/templates/`).
- Автоматическое **экранирование** значений через `th:text` / `th:href` (защита от XSS).
- Легко добавить новые типы писем: файл `.html` + один метод рендера.
- Приятный бонус: можно открывать шаблон в браузере и видеть статический вид.

---

## Шаг 7. Тесты

У `BePaidClient` (образец для этого плана) тестов нет вообще — но ретрай-логика и два уровня проверки ошибок в `UniSenderClient` достаточно нетривиальны (мы сами на этом спотыкались — см. баг с `List` vs объектом в ответе `sendSms`), поэтому стоит закрыть тестами именно `UniSenderClient` и `TemplateEngineImpl`. Новых зависимостей не нужно — `MockRestServiceServer` и AssertJ уже идут в `spring-boot-starter-test`.

### 7.1. `notification/UniSenderClientTest.java`

Без поднятия Spring-контекста — `RestClient` собирается вручную и привязывается к `MockRestServiceServer`.

```java
package by.marketplace.notification;

import by.marketplace.config.UnisenderProperties;
import by.marketplace.shared.exception.AppException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.ExpectedCount;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.*;

class UniSenderClientTest {

    private MockRestServiceServer server;
    private UniSenderClient client;

    @BeforeEach
    void setUp() {
        UnisenderProperties properties = new UnisenderProperties(
                "test-key", "ru", "TestSender", "Test", "sender@test.by", "123");

        RestClient.Builder builder = RestClient.builder()
                .baseUrl("https://api.unisender.com/" + properties.region() + "/api")
                .defaultUriVariables(Map.of("apiKey", properties.apiKey()));
        server = MockRestServiceServer.bindTo(builder).build();

        client = new UniSenderClient(builder.build(), properties);
    }

    @Test
    void sendSms_succeeds_whenResponseHasSmsId() {
        server.expect(requestTo(org.hamcrest.Matchers.containsString("/sendSms")))
                .andRespond(withSuccess("{\"result\":{\"sms_id\":123}}", MediaType.APPLICATION_JSON));

        client.sendSms("+375291234567", "text");

        server.verify();
    }

    @Test
    void sendSms_throws_onTopLevelApiError() {
        server.expect(requestTo(org.hamcrest.Matchers.containsString("/sendSms")))
                .andRespond(withSuccess("{\"error\":\"invalid api_key\",\"code\":\"invalid_api_key\"}", MediaType.APPLICATION_JSON));

        assertThatThrownBy(() -> client.sendSms("+375291234567", "text"))
                .isInstanceOf(AppException.class);
    }

    @Test
    void sendSms_retriesThreeTimes_on5xx() {
        server.expect(ExpectedCount.times(3), requestTo(org.hamcrest.Matchers.containsString("/sendSms")))
                .andRespond(withServerError());

        assertThatThrownBy(() -> client.sendSms("+375291234567", "text"))
                .isInstanceOf(AppException.class);

        server.verify();
    }

    @Test
    void sendSms_doesNotRetry_on4xx() {
        server.expect(ExpectedCount.once(), requestTo(org.hamcrest.Matchers.containsString("/sendSms")))
                .andRespond(withBadRequest());

        assertThatThrownBy(() -> client.sendSms("+375291234567", "text"))
                .isInstanceOf(AppException.class);

        server.verify();
    }

    @Test
    void sendEmail_throws_whenResultHasPerRecipientError() {
        server.expect(requestTo(org.hamcrest.Matchers.containsString("/sendEmail")))
                .andRespond(withSuccess("""
                        {"result":[{"index":0,"email":"a@b.com","errors":[{"code":"unchecked_sender_email","message":"not confirmed"}]}]}
                        """, MediaType.APPLICATION_JSON));

        assertThatThrownBy(() -> client.sendEmail("a@b.com", "subject", "<p>hi</p>"))
                .isInstanceOf(AppException.class);
    }
}
```

`sendSms_retriesThreeTimes_on5xx` реально ждёт ~1.5с (`backoff`: 500мс + 1с) — это настоящий `Thread.sleep`, не замокан. Медленно, но без рефакторинга `UniSenderClient` на внедряемый clock/sleep-стратегию по-другому не ускорить; для 4 тестов это не критично.

### 7.2. `notification/service/TemplateEngineImplTest.java`

`TemplateEngine` собирается вручную (без Spring-контекста) с резолвером на `classpath:templates/`.

```java
package by.marketplace.notification.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.thymeleaf.TemplateEngine;
import org.thymeleaf.templatemode.TemplateMode;
import org.thymeleaf.templateresolver.ClassLoaderTemplateResolver;

import static org.assertj.core.api.Assertions.assertThat;

class TemplateEngineImplTest {

    private TemplateEngineImpl renderer;

    @BeforeEach
    void setUp() {
        ClassLoaderTemplateResolver resolver = new ClassLoaderTemplateResolver();
        resolver.setPrefix("templates/");
        resolver.setSuffix(".html");
        resolver.setTemplateMode(TemplateMode.HTML);

        TemplateEngine templateEngine = new TemplateEngine();
        templateEngine.setTemplateResolver(resolver);

        renderer = new TemplateEngineImpl(templateEngine);
    }

    @Test
    void renderOtpHtml_containsCode() {
        assertThat(renderer.renderOtpHtml("654321")).contains("654321");
    }

    @Test
    void renderNotificationHtml_escapesHtmlInMessage() {
        String html = renderer.renderNotificationHtml("<script>alert(1)</script>");

        assertThat(html)
                .doesNotContain("<script>")
                .contains("&lt;script&gt;");
    }

    @Test
    void renderReportPublishedHtml_containsViewUrl() {
        assertThat(renderer.renderReportPublishedHtml("https://example.by/reports/view?token=abc"))
                .contains("https://example.by/reports/view?token=abc");
    }
}
```

`renderNotificationHtml_escapesHtmlInMessage` — проверка того самого тезиса про XSS-экранирование из Шага 6.4, а не просто слова на бумаге.

---

## Чек-лист перед запуском
- [ ] `sender_email` подтверждён в кабинете UniSender
- [ ] Создан список, `emailListId` прописан
- [ ] `apiKey` в env
- [ ] Для SMS — зарегистрированное альфа-имя `smsSender`