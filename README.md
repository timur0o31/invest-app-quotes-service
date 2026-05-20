# Quotes Service

Отдельный Ktor-сервис для котировок, рыночных цен, свечей и WebSocket-потока.

Сервис использует тот же JWT-контракт, что и `auth-service`:

- `JWT_SECRET`
- `JWT_ISSUER`
- claim `userId` внутри Bearer access token

## Что Делает Сервис

`quotes_service` не генерирует биржевую цену сам. Источник данных - `metrics_collector`, который публикует тики в Valkey-канал `quotes.ticks`.

Сервис делает следующее:

- подписывается на Valkey-канал `quotes.ticks`;
- хранит последнюю котировку по каждому `instrumentId`;
- отдает текущие котировки через HTTP;
- отдает live-обновления через WebSocket;
- читает свечи из ClickHouse;
- для `/quotes/market-price` выбирает исполняемую цену:
  - `BUY` -> `askPriceKopecks`;
  - `SELL` -> `bidPriceKopecks`.

Сейчас `bid` и `ask` рассчитываются синтетически от входящего `price_kopecks`:

```text
bidPriceKopecks = priceKopecks - 1
askPriceKopecks = priceKopecks + 1
```

То есть основной расчет цены приходит не от нас, мы только добавляем небольшой spread и выбираем нужную сторону для заявки.

## Сборка

```bash
cd /Users/timuralmetov/IdeaProjects/invest-app-quotes-service
./gradlew build
```

## Локальная Интеграция

Ожидаемые адреса:

| Сервис | URL |
| --- | --- |
| auth-service | `http://127.0.0.1:8081` |
| quotes_service | `http://127.0.0.1:8082` |
| Valkey | `redis://127.0.0.1:6379` |
| ClickHouse | `http://127.0.0.1:8123` |

Везде должны использоваться одинаковые JWT-настройки:

```bash
JWT_SECRET=dev-secret
JWT_ISSUER=invest-app
```

## 1. Поднять Metrics Collector

```bash
cd /Users/timuralmetov/IdeaProjects/mobile-apps-development/metrics_collector
docker compose up --build -d
docker compose ps
```

Проверить Valkey:

```bash
docker exec metrics_collector-valkey valkey-cli ping
```

Ожидаемый ответ:

```text
PONG
```

Посмотреть логи collector:

```bash
docker logs -f metrics_collector-quotes-collector
```

Collector должен публиковать котировки в канал `quotes.ticks`.

## 2. Поднять Инфраструктуру Auth Service

Перед запуском `auth-service` нужно поднять его Postgres. Зайди в проект `invest-app-auth-service` и запусти только `postgres`, чтобы не конфликтовать с Valkey из `metrics_collector`:

```bash
cd /Users/timuralmetov/IdeaProjects/invest-app-auth-service
docker compose -f docker-compose.infra.yml up -d postgres
docker compose -f docker-compose.infra.yml ps
```

Проверить, что Postgres принимает подключения:

```bash
docker exec postgres_infra pg_isready -U auth-user -d auth-db
```

Ожидаемо:

```text
accepting connections
```

## 3. Поднять Auth Service И Profile

Запусти в отдельном терминале:

```bash
cd /Users/timuralmetov/IdeaProjects/invest-app-auth-service

JDBC_DATABASE_URL=jdbc:postgresql://127.0.0.1:5436/auth-db \
DB_USER=auth-user \
DB_PASSWORD=auth-password \
JWT_SECRET=dev-secret \
JWT_ISSUER=invest-app \
VALKEY_URL=redis://127.0.0.1:6379 \
JAVA_TOOL_OPTIONS="-Dktor.deployment.port=8081" \
./gradlew run
```

Проверить, что сервис отвечает:

```bash
curl -i http://127.0.0.1:8081/
```

Ожидаемое тело ответа:

```text
Auth service is running
```

Profile в текущем `auth-service` - это ручка `/me`. После получения токена ниже ее нужно проверить, чтобы убедиться, что авторизация и profile работают.

## 4. Получить Access Token

Если пользователь уже существует, используй `login`:

```bash
LOGIN=$(curl -s -X POST http://127.0.0.1:8081/auth/login \
  -H 'Content-Type: application/json' \
  -d '{"email":"test@example.com","password":"password123"}')

ACCESS=$(echo "$LOGIN" | jq -r .accessToken)
echo "$ACCESS"
```

Если пользователя еще нет, сначала зарегистрируй его:

```bash
REGISTER=$(curl -s -X POST http://127.0.0.1:8081/auth/register \
  -H 'Content-Type: application/json' \
  -d '{"email":"test@example.com","password":"password123"}')

ACCESS=$(echo "$REGISTER" | jq -r .accessToken)
echo "$ACCESS"
```

Проверить профиль в `auth-service`:

```bash
curl -s http://127.0.0.1:8081/me \
  -H "Authorization: Bearer $ACCESS" | jq
```

Ожидаемый ответ:

```json
{
  "id": "...",
  "email": "test@example.com"
}
```

## 5. Поднять Quotes Service

Запусти в отдельном терминале:

```bash
cd /Users/timuralmetov/IdeaProjects/invest-app-quotes-service

JWT_SECRET=dev-secret \
JWT_ISSUER=invest-app \
VALKEY_URL=redis://127.0.0.1:6379 \
VALKEY_QUOTES_CHANNEL=quotes.ticks \
CLICKHOUSE_ENDPOINT=http://127.0.0.1:8123 \
CLICKHOUSE_DATABASE=default \
CLICKHOUSE_TABLE=raw_ticks \
CLICKHOUSE_USERNAME=collector \
CLICKHOUSE_PASSWORD=collector_pass \
JAVA_TOOL_OPTIONS="-Dktor.deployment.port=8082" \
./gradlew run
```

Проверить, что сервис отвечает:

```bash
curl -i http://127.0.0.1:8082/
```

Ожидаемое тело ответа:

```text
Quotes service is running
```

В логах сервиса должны появляться строки такого вида:

```text
Accepted quote instrumentId=1002
```

Это значит, что `quotes_service` подключился к Valkey и получает котировки.

## 6. Проверить JWT-Связку В Quotes Service

```bash
curl -s http://127.0.0.1:8082/me \
  -H "Authorization: Bearer $ACCESS" | jq
```

Ожидаемый ответ:

```json
{
  "id": "...",
  "email": "test@example.com"
}
```

Негативная проверка без токена:

```bash
curl -i http://127.0.0.1:8082/me
```

Ожидаемо: `401 Unauthorized`.

## 7. Проверить Текущие Котировки

Возьми любой `instrumentId` из логов `quotes_service`, например `1002`:

```bash
curl -s "http://127.0.0.1:8082/quotes/current?instrumentIds=1002" \
  -H "Authorization: Bearer $ACCESS" | jq
```

Ожидаемо: JSON-массив с объектом котировки.

Если массив пустой, возьми другой `instrumentId` из логов или опубликуй предсказуемую тестовую котировку:

```bash
docker exec -i metrics_collector-valkey valkey-cli PUBLISH quotes.ticks \
'{"seq_no":1,"ts_unix_ms":1778605586199,"instrument_id":1369,"price_kopecks":610000,"qty_lots":4,"side":1}'
```

После этого проверь:

```bash
curl -s "http://127.0.0.1:8082/quotes/current?instrumentIds=1369" \
  -H "Authorization: Bearer $ACCESS" | jq
```

Ожидаемые поля котировки:

```json
[
  {
    "type": "quote",
    "instrumentId": 1369,
    "lastPriceKopecks": 610000,
    "bidPriceKopecks": 609999,
    "askPriceKopecks": 610001
  }
]
```

## 8. Проверить Market Price

Цена для покупки:

```bash
curl -s "http://127.0.0.1:8082/quotes/market-price?instrumentId=1369&side=BUY" \
  -H "Authorization: Bearer $ACCESS" | jq
```

Ожидаемый ответ:

```json
{
  "instrumentId": 1369,
  "side": "BUY",
  "priceKopecks": 610001
}
```

Цена для продажи:

```bash
curl -s "http://127.0.0.1:8082/quotes/market-price?instrumentId=1369&side=SELL" \
  -H "Authorization: Bearer $ACCESS" | jq
```

Ожидаемый ответ:

```json
{
  "instrumentId": 1369,
  "side": "SELL",
  "priceKopecks": 609999
}
```

Негативная проверка для инструмента без цены:

```bash
curl -i "http://127.0.0.1:8082/quotes/market-price?instrumentId=999999&side=BUY" \
  -H "Authorization: Bearer $ACCESS"
```

Ожидаемо: `404` и `PRICE_UNAVAILABLE`.

## 9. Проверить Candles

Сначала проверь, что в ClickHouse есть сырые тики:

```bash
docker exec metrics_collector-clickhouse clickhouse-client \
  --user collector \
  --password collector_pass \
  --query "SELECT count() FROM default.raw_ticks"
```

Затем запроси свечи:

```bash
curl -s "http://127.0.0.1:8082/candles?instrumentId=1369&period=1m" \
  -H "Authorization: Bearer $ACCESS" | jq
```

Ожидаемо: JSON-массив. Он может быть пустым, если в ClickHouse еще нет строк для этого `instrumentId`.

Если для `1369` свечей нет, попробуй инструмент из логов сервиса:

```bash
curl -s "http://127.0.0.1:8082/candles?instrumentId=1002&period=1m" \
  -H "Authorization: Bearer $ACCESS" | jq
```

Негативная проверка для неподдерживаемого периода:

```bash
curl -i "http://127.0.0.1:8082/candles?instrumentId=1002&period=10s" \
  -H "Authorization: Bearer $ACCESS"
```

Ожидаемо: `400 Bad Request`.

## 10. Проверить WebSocket В Postman

Создай WebSocket-request и подключись по адресу:

```text
ws://127.0.0.1:8082/quotes?token=<ACCESS_TOKEN>
```

После подключения в поле **Message** вставь подписку:

```json
{"action":"subscribe","instrumentIds":[1000,1001,1002,1003,1004,1005,1006,1007,1008,1009]}
```

Обязательно нажми синюю кнопку **Send**. Без этого подписка не отправится, и котировки приходить не будут.

После отправки в блоке **Response** должны появиться:

1. исходящее сообщение `subscribe`;
2. ответ сервиса `{"type":"subscribed", ...}`;
3. входящие сообщения `{"type":"quote", ...}` по тем `instrumentId`, на которые оформлена подписка.

Если сообщения долго не приходят, возьми `instrumentId` из логов `quotes_service` или опубликуй тестовую котировку:

```bash
docker exec -i metrics_collector-valkey valkey-cli PUBLISH quotes.ticks \
'{"seq_no":999,"ts_unix_ms":1778605586199,"instrument_id":1002,"price_kopecks":777777,"qty_lots":1,"side":1}'
```

## Критерии Успешной Проверки

Интеграция работает, если:

- `auth-service /me` возвращает авторизованного пользователя
- `quotes_service /me` возвращает того же пользователя по тому же токену
- в логах `quotes_service` есть `Accepted quote instrumentId=...`
- `/quotes/current` возвращает котировки из Valkey
- `/quotes/market-price` возвращает цену покупки и продажи
- `/candles` ходит в ClickHouse и возвращает массив или понятную ошибку валидации
- WebSocket возвращает `subscribed` и затем live-сообщения `quote`

## Если Что-То Не Работает

`InvalidURIException` для Valkey:

Используй URI-формат:

```bash
VALKEY_URL=redis://127.0.0.1:6379
```

`401 Unauthorized`:

- токен не передан
- токен истек
- `JWT_SECRET` или `JWT_ISSUER` отличаются между `auth-service` и `quotes_service`

Пустой ответ `/quotes/current`:

- возьми `instrumentId` из логов `quotes_service`
- или опубликуй тестовую котировку для `1369`

`/candles` возвращает `503`:

- ClickHouse не запущен
- неправильно указаны ClickHouse env-переменные
- таблица `default.raw_ticks` отсутствует

WebSocket подключился, но сообщения не приходят:

- проверь, что после подключения ты нажал **Send** для сообщения `subscribe`
- проверь, что `instrumentId` в подписке реально приходит в логах сервиса
- подпишись сразу на несколько инструментов из диапазона `1000..1029`

Порт занят:

Поменяй порт запуска:

```bash
JAVA_TOOL_OPTIONS="-Dktor.deployment.port=8084"
```
