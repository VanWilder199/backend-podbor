# Block 5 — av.by парсер + CarService + ReportService (Фаза D)

## Контекст

`PLAN_TELEGRAM_INSPECTOR.md` (Фаза D) изначально предполагал стаб: `CarService.findOrCreateByUrl` создаёт `cars` только по URL, без парсинга. Но в уже накатанной `V005__create_car_report_media_tables.sql` колонка `cars.vin` — `NOT NULL`, а без парсинга VIN взять неоткуда. Решение: не городить стаб, а сразу реализовать Block 5 (`AvByParser`) из `IMPLEMENTATION_PLAN.md`, целиком (пользовательское решение) — вместе с `findByVin`, `createReportRequest`, `CarController`.

**Важное открытие** (разобрали реальную страницу `cars.av.by/audi/a4/137711094`): VIN на странице **замаскирован** — виден только префикс из 7 символов (`WAUZZZ8`), остальное — `**********`. Полный VIN av.by продаёт отдельно ("Купить полный отчёт"), бесплатным парсингом не достать.

**Решение по VIN** (подтверждено пользователем): `cars.vin` — nullable, храним частичный VIN как есть. Полный VIN проставится позже отдельным механизмом, когда подборщик его укажет при осмотре — вне рамок этой сессии, TODO.

---

## Найденные CSS-селекторы

Часть полей — чистые structured-data (`itemprop`), их эффективно ловить через атрибут `content`/`href`, не текстом:

| Поле | Селектор (Jsoup CSS) | Откуда брать | Пример |
|---|---|---|---|
| make (бренд) | `span[itemprop=brand]` | атрибут `content` | `Audi` |
| canonical url | `link[itemprop=url]` | атрибут `href` | `https://cars.av.by/audi/a4/137711094` |
| VIN (частичный) | `.card-vin__button b` | текст | `WAUZZZ8` |
| model | `.breadcrumb-item` — элемент, где вложенный `span[itemprop=position]` имеет `content="3"` | `title`/текст соседнего `a` | `A4` |
| year | `.card__params` | текст, регэксп `(\d{4})\s*г` на весь текст блока (`2008 г., вариатор, 1,8 л, бензин, 280 000 км`) | `2008` |

Не парсим (нет колонки в схеме, не нужно сейчас): `price`, `priceCurrency`, `mileage`, `availability` (`listing_status` остаётся на дефолте `'active'` из миграции — у нас нет примера HTML "снятого с продажи" объявления, чтобы понять реальный маппинг, гадать не стоит).

Сохраните реальный HTML этого объявления (он уже есть в этом чате) как тестовую фикстуру — так `AvByParserTest` не будет ходить в сеть.

---

## Гочи, найденные в уже накатанной схеме (V005)

1. **`cars.vin NOT NULL`** → менять на nullable (см. выше).
2. **`report_section.summary TEXT NOT NULL` без `DEFAULT`** — при вставке 7 пустых секций в `ReportService.createReport` нужно явно передавать `summary = ""`, иначе INSERT упадёт на constraint.
3. **Таблица называется `report_section` (единственное число)**, не `report_sections`, как в тексте `PLAN_TELEGRAM_INSPECTOR.md` — при кодогенерации jOOQ-класс будет `ReportSection`/`REPORT_SECTION`.
4. **Решено: отдельного `/cars/parse` не будет.** `findOrCreateByUrl` вызывается изнутри `POST /inspector/reports` (шаг 7) — эндпоинт и так уже под `/inspector/**`, `inspectorChain` матчит его без правок security-конфига. Причина: ни один сценарий пока не требует регистрировать машину отдельно от создания отчёта, а отдельный эндпоинт означал бы лишний round-trip для бота и лишний security-matcher ради него одного (YAGNI).
5. **`report_requests` таблицы нет** — нужна новая миграция (`V006`), `IMPLEMENTATION_PLAN.md` держал её в V004, но в этом репо V004 уже занят под inspector-таблицы.

---

## Шаги реализации

### 1. Миграция: `cars.vin` nullable
`V005__create_car_report_media_tables.sql`: `vin TEXT NOT NULL` → `vin TEXT`.
Проверка: `./gradlew flywayMigrate generateJooq` → в сгенерированном `Cars.java` `VIN` должен стать `nullable(true)`.

### 2. Новая миграция `V006__create_report_requests_table.sql`
```sql
CREATE TABLE report_requests (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    car_id UUID NOT NULL REFERENCES cars(id),
    buyer_id UUID NOT NULL REFERENCES users(id),
    email CITEXT,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE UNIQUE INDEX report_requests_car_buyer_idx ON report_requests (car_id, buyer_id);
```
Уникальный индекс — чтобы `createReportRequest` не плодил дубли (тот же принцип, что и `reports_car_inspector_idx`).

### 3. `car/AvByParser.java`
```java
public record CarData(String vin, String make, String model, Integer year) {}

@Component
public class AvByParser {
    CarData parse(String avbyUrl); // throws AppException(CAR_LISTING_NOT_FOUND | PARSER_ERROR)
}
```

#### 3.0 Что такое User-Agent и зачем его подделывать

`User-Agent` — обычный HTTP-заголовок запроса, которым клиент представляется серверу: браузер, ОС, версия (`Mozilla/5.0 (Windows NT 10.0...) Chrome/120...`). Сервер может смотреть на него и решать, что отдавать — а многие сайты (в т.ч. av.by) блокируют или иначе обслуживают запросы, где `User-Agent` явно указывает на бота/библиотеку (Jsoup по умолчанию шлёт что-то вроде `Jsoup/1.18.3`, что легко палится и ry блокируется анти-бот защитой).

`.userAgent(USER_AGENT)` — просто подменяет этот заголовок на строку обычного браузера, чтобы сервер не отличал наш запрос от запроса из Chrome:
```java
private static final String USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36";
```
Это стандартная и легальная практика для парсинга публичных (не требующих авторизации) страниц — не путать с обходом платного контента: мы читаем то же самое объявление, которое видит любой посетитель сайта без логина.

#### 3.1 Типы Jsoup — что от чего зависит

- `Jsoup` — класс со статическими методами, точка входа.
- `Jsoup.connect(url)` → `Connection` — "билдер" запроса: `.userAgent(...)`, `.timeout(...)`, а в конце `.get()` — реально идёт в сеть.
- `.get()` → `Document` — вся распарсенная HTML-страница. `Document` — подкласс `Element` (наследует все его методы).
- `Element` — один узел HTML (тег). Методы: `.select(...)`, `.selectFirst(...)`, `.attr(...)`, `.text()`.
- `Elements` — по сути `List<Element>`, возвращается из `.select(...)`.

```java
Document doc = Jsoup.connect(avbyUrl)
        .userAgent(USER_AGENT)
        .timeout(TIMEOUT_MS)
        .get();
```
Импорты: `org.jsoup.Jsoup`, `org.jsoup.nodes.Document`.

#### 3.2 `select` vs `selectFirst`

- `doc.select("span[itemprop=brand]")` → `Elements` — список всех совпадений, никогда не `null` (может быть пустым).
- `doc.selectFirst("span[itemprop=brand]")` → `Element` **или `null`**, если ничего не нашлось. Для полей, которых на странице ровно одно (make, VIN, `.card__params`) — используйте `selectFirst`.

`[itemprop=brand]` в селекторе — "у тега есть атрибут `itemprop` со значением `brand`" (CSS-синтаксис атрибутного селектора).

#### 3.3 `attr(...)` vs `text()`

- `element.attr("content")` — значение HTML-атрибута. Если атрибута нет — вернёт `""` (пустую строку, не `null`). `null` возможен только если сам `element` — `null` (т.е. `selectFirst` ничего не нашёл).
- `element.text()` — видимый текст внутри тега, нормализует пробелы (`&nbsp;` → обычный пробел).

**make** — значение лежит в атрибуте (`<span content="Audi" itemprop="brand">`, сам тег пустой):
```java
Element makeEl = doc.selectFirst("span[itemprop=brand]");
if (makeEl == null) {
    throw new AppException(ErrorCode.PARSER_ERROR);
}
String make = makeEl.attr("content");
```

**VIN** — значение в тексте (`<span><b>WAUZZZ8</b>...`):
```java
Element vinEl = doc.selectFirst(".card-vin__button b");
String vin = vinEl != null ? vinEl.text() : null;
```
Тут **не бросаем** `PARSER_ERROR`, если VIN не нашёлся — `cars.vin` nullable, и не на каждом объявлении вообще есть блок VIN-проверки. А вот отсутствие `make`/`model`/`year` — это уже "разметка сломалась", туда `PARSER_ERROR`.

#### 3.4 Модель — нужен цикл, готового CSS-селектора нет

Хлебная крошка — несколько `<li class="breadcrumb-item">`, нужен третий (где `itemprop="position"` содержит `content="3"`). CSS не умеет "третий сосед с таким атрибутом" — перебираем вручную:
```java
Elements breadcrumbItems = doc.select(".breadcrumb-item");
String model = null;
for (Element item : breadcrumbItems) {
    Element positionEl = item.selectFirst("span[itemprop=position]");
    if (positionEl != null && "3".equals(positionEl.attr("content"))) {
        Element linkEl = item.selectFirst("a[itemprop=item]");
        if (linkEl != null) {
            model = linkEl.attr("title");
        }
    }
}
```
`item.selectFirst(...)` — вызывается не на `doc`, а на конкретном `item` (`Element`): поиск идёт только внутри этого элемента. У любого `Element` (и `Document` в том числе) есть свой `.select`/`.selectFirst`.
После цикла: `model == null` → `PARSER_ERROR`.

#### 3.5 Год — регэксп (`Pattern`/`Matcher`)

```java
private static final Pattern YEAR_PATTERN = Pattern.compile("(\\d{4})\\s*г");
```
- `Pattern` — скомпилированный шаблон регулярного выражения; компилируется один раз, поэтому `static final`, а не внутри метода.
- `\\d{4}` — 4 цифры подряд (в Java-строке `\d` экранируется как `\\d`).
- `(...)` — группа захвата, достаётся через `matcher.group(1)`.

```java
Element paramsEl = doc.selectFirst(".card__params");
if (paramsEl == null) {
    throw new AppException(ErrorCode.PARSER_ERROR);
}
Matcher matcher = YEAR_PATTERN.matcher(paramsEl.text());
Integer year = matcher.find() ? Integer.parseInt(matcher.group(1)) : null;
```
- `pattern.matcher(text)` — создаёт `Matcher` для конкретной строки.
- `matcher.find()` — ищет первое совпадение где угодно в строке (`true`/`false`); в отличие от `matches()`, не требует совпадения всей строки целиком.
- `matcher.group(1)` — то, что попало в группу `(...)`.

(Решите сами: `year == null` — это тоже `PARSER_ERROR` или допустимое состояние? В таблице селекторов выше он отмечен как обязательный, но жёсткого требования нет.)

#### 3.6 Сеть/HTTP-ошибки — `try/catch` снаружи всей логики

`Jsoup.connect(...).get()` бросает checked `IOException`. При HTTP-статусе не 2xx — подкласс `org.jsoup.HttpStatusException` (тоже `IOException`, плюс метод `getStatusCode()`):
```java
try {
    Document doc = Jsoup.connect(avbyUrl).userAgent(USER_AGENT).timeout(TIMEOUT_MS).get();
    // вся логика извлечения полей — тоже внутри try:
    // AppException(PARSER_ERROR) внутри — это RuntimeException, пролетает наружу сам, ловить не нужно
    return new CarData(vin, make, model, year);
} catch (HttpStatusException e) {
    if (e.getStatusCode() == 404) {
        throw new AppException(ErrorCode.CAR_LISTING_NOT_FOUND);
    }
    throw new AppException(ErrorCode.PARSER_ERROR);
} catch (IOException e) {
    throw new AppException(ErrorCode.PARSER_ERROR);
}
```
Порядок `catch`-блоков важен: `HttpStatusException` — подкласс `IOException`, его `catch` обязан идти раньше более общего — иначе компилятор Java выдаст ошибку "unreachable catch block".

Импорты: `org.jsoup.HttpStatusException`, `java.io.IOException`, `java.util.regex.Pattern`, `java.util.regex.Matcher`.

#### 3.7 Общее

- Новые `ErrorCode`: `CAR_LISTING_NOT_FOUND` (404), `PARSER_ERROR` (502).
- Все селекторы (строки типа `"span[itemprop=brand]"`, `".card-vin__button b"` и т.д.) — вынести в `private static final String` константы в начале класса.

### 4. `car/CarService.java` (+ impl)
Тот же паттерн апсерта, что уже в `OtpService.upsertBySms`/`upsertByEmail` (`onConflict(...).doUpdate().set(...).returning(ID).fetchOne().getId()`), только конфликт по `AVBY_LISTING_URL`, и на конфликте заодно обновляются `VIN/MAKE/MODEL/YEAR` (данные объявления могут поменяться).

```java
UUID findOrCreateByUrl(String avbyUrl);      // parser.parse() → upsert по avby_listing_url
Optional<CarDto> findByVin(String vin);      // прямой SELECT по VIN; учтите — VIN частичный, поиск неточный
UUID createReportRequest(UUID buyerId, UUID carId, String email); // INSERT ... ON CONFLICT DO NOTHING
```

### 5. `car/CarController.java`
```
GET  /cars/search?vin=...        — покупатель, под defaultChain (JWT)
POST /cars/{carId}/request       — покупатель, под defaultChain (JWT)
```
`POST /cars/parse` не создаём — см. гочу №4.

### 6. `report/ReportService.java` (+ impl) — закрывает Фазу D `PLAN_TELEGRAM_INSPECTOR.md`
```java
public enum SectionKey { EXTERIOR, PAINT, INTERIOR, ENGINE, SUSPENSION, ELECTRICS, DOCUMENTS } // order_no 1..7

@Transactional
UUID createReport(UUID inspectorId, UUID carId);
// INSERT INTO reports(...) + 7×INSERT INTO report_section(section_key, order_no, summary="")
```

### 7. Эндпоинт `POST /inspector/reports`
Единственная точка входа для регистрации машины по ссылке — заменяет собой `/cars/parse` (см. гочу №4). В `InspectorController` (или новом `ReportController` под `/inspector/**`, чтобы использовать уже готовую `inspectorChain`):
```java
@PostMapping("/reports")
ResponseEntity<Map<String, UUID>> createReport(
    @AuthenticationPrincipal TelegramUser user,
    @Valid @RequestBody CreateReportRequest req // { avbyUrl }
);
// findByTelegramId(user.id()).orElseThrow(INSPECTOR_NOT_FOUND)
//   → carService.findOrCreateByUrl(req.avbyUrl())
//   → reportService.createReport(inspectorId, carId)
```

---

## Проверка после реализации

- `./gradlew compileJava compileTestJava` после каждого шага.
- `./gradlew flywayMigrate generateJooq` после шагов 1 и 2.
- `AvByParserTest` — юнит на сохранённой HTML-фикстуре (без сети): проверяет `vin`/`make`/`model`/`year`; отдельно — `CAR_LISTING_NOT_FOUND` на 404.
- `CarService` — тест на upsert: два вызова `findOrCreateByUrl` с одним URL → один и тот же `carId`, вторые вызовы обновляют поля.
- `ReportService` — `createReport` → 1 строка `reports` + 7 строк `report_section` с верными `section_key`/`order_no`.
- Интеграционный: `POST /inspector/reports {avbyUrl}` → 200/201 `{reportId}`; в БД — согласованные `cars`/`reports`/`report_section`.
- Регрессия: существующие `AuthControllerTest`, `InspectorFlowTest`, `TelegramInitDataValidatorTest` не задеты.
