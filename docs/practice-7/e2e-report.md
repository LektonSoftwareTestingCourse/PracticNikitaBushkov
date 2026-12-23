# E2E-отчёт: СМП (практика 7)

## 1. Summary

| Всего сценариев | Пройдено (обычная сборка) | Упало (сборка с дефектами) | Оформлено баг-репортов |
|---:|---:|---:|---:|
| 5 | 5 | 3 (SC-002, SC-003, SC-004) | 3 (BR-001 - BR-003) |

Все сценарии лежат в `services/e2e-tests/src/test/java/com/processing/e2e/tests/TrE2eTest.java`, ходят через Gateway `http://localhost:8080`. Каждый сам создаёт карту через `POST /api/cards` и использует свои `stan`, `terminalId` и `merchantId`. Ожидания через Awaitility.

- **Обычная сборка:** `mvn -B -f services/pom.xml -pl e2e-tests -am test -DskipE2eTests=false` - `Tests run: 13, Failures: 0` (5 новых сценариев и 8 старых тестов). `TrE2eTest` при повторном прогоне на том же стенде тоже прошёл 5/5.
- **Сборка с дефектами:** `Tests run: 13, Failures: 3` - упали SC-002 (данные), SC-003 (данные) и SC-004 (ответ, данные, след). SC-001 и SC-005 прошли.

## 2. Сценарии

| Сценарий | Баланс | Дневной / месячный лимит | Сумма |
|---|---:|---:|---:|
| SC-001 | 10 000 | 100 000 / 1 000 000 | 1 500 |
| SC-002 | 500 | 1 000 000 / 10 000 000 | 1 000 |
| SC-003 | 500 000 | 1 000 / 10 000 000 | 5 000 |
| SC-004 | 10 000 | 100 000 / 1 000 000 | 1 500 |
| SC-005 | 10 000 | 100 000 / 1 000 000 | 1 500 |

### SC-001: Покупка APPROVED
- **Шаги:** создать карту, дождаться `CardServiceCreationEvent`, отправить `POST /api/transactions` с `mti=0100`, `processingCode=000000`; проверить ответ, `GET /api/cards/{pan}`, БД, логгер и уведомления.
- **Ответ:** HTTP 200, `APPROVED`, `responseCode=00`, `rrn` и `authCode` не пустые.
- **Данные:** баланс через Gateway и в БД 8 500; в `limit_usage` 1 500/1 500; в `reservations` один `RESERVED`.
- **След:** логгер находит транзакцию по `pan` с тем же `stan`, `rrn`, `authCode` и суммой; в `card_notifications` есть `CardServiceReserveEvent`.
- **Результат:** обычная сборка - PASS, с дефектами - PASS.

### SC-002: Отказ 51 (недостаточно средств)
- **Шаги:** создать карту с балансом 500, отправить покупку на 1 000; проверить ответ, баланс, `limit_usage`, `reservations`, логгер и уведомления.
- **Ответ:** HTTP 200, `DECLINED`, `responseCode=51`, `declineReason=INSUFFICIENT_FUNDS`, `rrn=null`, `authCode=null`.
- **Данные:** баланс через Gateway и в БД остался 500; записей в `limit_usage` и `reservations` нет.
- **След:** в логгере есть `DECLINED` с причиной `INSUFFICIENT_FUNDS` и суммой 1 000; уведомлений reserve/rollback нет (уведомление о создании карты доставлено).
- **Результат:** обычная сборка - PASS, с дефектами - FAIL на данных (BR-001).

### SC-003: Отказ 61 (превышен лимит)
- **Шаги:** создать карту с балансом 500 000 и дневным лимитом 1 000, отправить покупку на 5 000; проверить ответ, баланс, лимиты, резервы, логгер и уведомления.
- **Ответ:** HTTP 200, `DECLINED`, `responseCode=61`, `declineReason=EXCEEDS_AMOUNT_LIMIT`, `rrn=null`, `authCode=null`.
- **Данные:** баланс через Gateway и в БД остался 500 000; записей в `limit_usage` и `reservations` нет.
- **След:** на обычной сборке в логгере есть `DECLINED` с причиной `EXCEEDS_AMOUNT_LIMIT` и суммой 5 000; reserve/rollback-уведомлений нет.
- **Результат:** обычная сборка - PASS, с дефектами - FAIL на данных (BR-002).

### SC-004: Возврат и защита от повтора
- **Шаги:** создать карту, купить на 1 500 и получить `rrn`; два раза отправить `POST /api/cards/{pan}/rollback` с `{"rrn": rrn, "pan": pan, "amount": 1500}`; проверить оба ответа, баланс, БД, логгер и уведомления.
- **Ответ:** покупка `APPROVED/00`; первый возврат HTTP 200, `availableBalance=10 000`; второй - HTTP 409, `RollbackAlreadySatisfiedException`, `serviceName=card-management`.
- **Данные:** после покупки 8 500 и резерв `RESERVED`; после двух возвратов баланс 10 000, резерв один `ROLLED_BACK`, в `reservation_rollbacks` одна строка на 1 500.
- **След:** в логгере `APPROVED` с нужным `stan`, `rrn`, `authCode`; в `card_notifications` по одному `CardServiceReserveEvent` и `CardServiceRollbackEvent`.
- **Результат:** обычная сборка - PASS, с дефектами - FAIL на ответе, данных и следе (BR-003).

### SC-005: Недоступность RabbitMQ, ответ 96 и откат резерва
- **Шаги:** создать карту, остановить `rabbitmq` через `docker compose stop`, дождаться недоступности Management API; отправить покупку на 1 500; проверить ответ, данные и след, пока RabbitMQ лежит; в `finally` поднять `rabbitmq` и дождаться его API и health notification-service.
- **Ответ:** HTTP 200, `DECLINED`, `responseCode=96`, `declineReason=System error`, `rrn=null`, `authCode=null`.
- **Данные:** баланс через Gateway и в БД 10 000; резерв `ROLLED_BACK`, в `reservation_rollbacks` одна строка на 1 500.
- **След:** пока RabbitMQ остановлен, записи в логгере по этому `pan` нет (проверка через Awaitility 2 секунды); `CardServiceReserveEvent` и `CardServiceRollbackEvent` не появляются. `outbox_event` тестом не проверяется.
- **Результат:** обычная сборка - PASS, с дефектами - PASS.

## 3. Прогон против сборки с дефектами

```bash
docker compose down -v
docker compose -f docker-compose.yaml -f docker-compose.practice-7-bugs.yml up -d --wait --wait-timeout 600
mvn -B -f services/pom.xml -pl e2e-tests -am test -DskipE2eTests=false
```

Итог: `Tests run: 13, Failures: 3` - 8 старых тестов прошли, упали SC-002 (`TrE2eTest.java:85`), SC-003 (`TrE2eTest.java:109`) и SC-004 (`TrE2eTest.java:139`).

| Проверка | Сценарий | Звено | Ожидали | Получили |
|---|---|---|---|---|
| Отказ 51 | SC-002 | данные | Баланс 500, резерва и `limit_usage` нет | Баланс -500, `limit_usage` 1000/1000, резерв `RESERVED`, уведомление о резерве (BR-001) |
| Отказ 61 | SC-003 | данные | Баланс 500 000, `limit_usage` и резерва нет | Баланс 500 000, но `limit_usage` 5000/5000 (BR-002) |
| Повтор возврата | SC-004 | ответ, данные, след | HTTP 409, баланс 10 000, один возврат и одно уведомление | HTTP 200, баланс 11 500, два возврата на 1 500, два `CardServiceRollbackEvent` (BR-003) |

## 4. Баг-репорты

### BR-001: Отказ 51 по недостатку средств списывает деньги с карты и создаёт резерв
- **ID:** BR-001
- **Шаги:** 1. Поднять стенд с `docker-compose.practice-7-bugs.yml`. 2. Создать карту: `POST /api/cards`, баланс 500, лимиты 1000000/10000000, `cardholderName="TEST HOLDER"`. 3. Отправить `POST /api/transactions` на 1000, `mti=0100`, `processingCode=000000`, `currencyCode=643`, `stan=665352`, `terminalId=TRM15667`. 4. Проверить ответ, карту, БД (`cards`, `limit_usage`, `reservations`, `card_notifications`) и логгер.
- **Ожидалось:** по сценарию 2 практики 7 при недостатке средств ответ `DECLINED/51`, баланс не меняется, резерва и `limit_usage` нет, уведомления о резерве нет.
- **Получено:** ответ корректный (`DECLINED/51`), но баланс стал -500, создан резерв `RESERVED` на 1000, в `limit_usage` записано 1000/1000, отправлено `CardServiceReserveEvent`.
- **Доказательства:** ответ Gateway: `{"mti":"0100","stan":"665352","rrn":null,"authCode":null,"responseCode":"51","status":"DECLINED","declineReason":"INSUFFICIENT_FUNDS","processingTimeMs":28}`. `GET /api/cards/4000009046748235` и `cards.available_balance` - `-500`. БД: `limit_usage` 1000/1000, резерв `rrn=635400000005`, `status=RESERVED`; в `card_notifications` `CardServiceReserveEvent` на 1000. В логгере запись `DECLINED/INSUFFICIENT_FUNDS` есть.
- **Severity:** критическая - деньги списываются при отказе, баланс уходит в минус. **Priority:** высокий - затрагивает деньги клиента.
- **Связи:** требование к отказу 51 (баланс не меняется, резерва нет), SC-002. **Воспроизводимость:** 3 из 3; повторы на PAN `4000003028067748` и `4000007755205553` тоже дали -500.

### BR-002: Отказ 61 по превышению лимита увеличивает счётчики `limit_usage`
- **ID:** BR-002
- **Шаги:** 1. Поднять стенд с `docker-compose.practice-7-bugs.yml`. 2. Создать карту: баланс 500000, дневной лимит 1000, месячный 10000000. 3. Отправить `POST /api/transactions` на 5000, `stan=665355`, `terminalId=TRM15670`, `mti=0100`. 4. Проверить ответ, баланс, `limit_usage`, `reservations`, логгер и уведомления.
- **Ожидалось:** по сценарию 3 практики 7 при превышении лимита ответ `DECLINED/61`, баланс и счётчики лимитов не меняются, резерва нет.
- **Получено:** ответ корректный (`DECLINED/61/EXCEEDS_AMOUNT_LIMIT`), баланс 500000, резерва нет, но в `limit_usage` появилась строка 5000/5000.
- **Доказательства:** ответ Gateway: `{"mti":"0100","stan":"665355","rrn":null,"authCode":null,"responseCode":"61","status":"DECLINED","declineReason":"EXCEEDS_AMOUNT_LIMIT","processingTimeMs":11}`. `GET /api/cards/4000004196132066` и `cards.available_balance` - 500000. БД: `limit_usage` 5000/5000; `reservations` и `reservation_rollbacks` по этому PAN пустые, reserve/rollback-уведомлений в `card_notifications` нет.
- **Severity:** существенная - отклонённая покупка расходует лимит, следующие операции могут получить 61. **Priority:** средний - деньги не списываются, но данные и доступный лимит ломаются.
- **Связи:** требование к отказу 61 (лимиты не меняются), SC-003. **Воспроизводимость:** 3 из 3; повторы на PAN `4000005096930665` и `4000006906499404` тоже дали 5000/5000.

### BR-003: Повторный возврат по тому же RRN зачисляет деньги второй раз и возвращает 200 вместо 409
- **ID:** BR-003
- **Шаги:** 1. Поднять стенд с `docker-compose.practice-7-bugs.yml`. 2. Создать карту с балансом 10000, лимитами 100000/1000000. 3. Купить на 1500: `stan=665358`, `terminalId=TRM15673`, получить `rrn=635400000008`. 4. Дважды отправить `POST /api/cards/4000001333274363/rollback` с `{"rrn":"635400000008","pan":"4000001333274363","amount":1500}`. 5. Проверить ответы, баланс, БД, логгер и уведомления.
- **Ожидалось:** по сценарию 4 практики 7 первый возврат возвращает 10000, повтор по тому же `rrn` отклоняется с HTTP 409 (`RollbackAlreadySatisfiedException`) и деньги второй раз не приходят.
- **Получено:** первый возврат HTTP 200, баланс 10000; второй возврат тоже HTTP 200, баланс 11500. В БД две строки возврата на 1500 (сумма 3000) и два уведомления `CardServiceRollbackEvent`.
- **Доказательства:** покупка (HTTP 200): `{"mti":"0100","stan":"665358","rrn":"635400000008","authCode":"JLRO4U","responseCode":"00","status":"APPROVED","declineReason":null,"processingTimeMs":22}`. Первый возврат (HTTP 200): `availableBalance=10000`. Второй возврат (HTTP 200): `{"id":"bed07140-2095-47b5-a1be-db086db93676","pan":"4000001333274363","availableBalance":11500,"dailyLimit":100000,"monthlyLimit":1000000}`. `cards.available_balance=11500`; `reservation_rollbacks` - две строки по 1500; `card_notifications` - два `CardServiceRollbackEvent` на 1500 и один `CardServiceReserveEvent`. В логгере одна `APPROVED`-транзакция.
- **Severity:** критическая - повторный возврат создаёт лишние деньги. **Priority:** высокий - нарушена идемпотентность финансовой операции.
- **Связи:** требование к возврату (повтор по тому же `rrn` не возвращает деньги дважды), контракт `POST /api/cards/{pan}/rollback`, SC-004. **Воспроизводимость:** 3 из 3; повторы на PAN `4000006715001987` (`rrn=635400000009`) и `4000007024676428` (`rrn=635400000010`) тоже дали 200 и баланс 11500.
