# Практика 6. Интеграционное тестирование

## 1. Граница unit- и интеграционных тестов

Unit-тесты практики 4 проверяют бизнес-логику на моках: ветвления, расчёты,
валидацию DTO. Они не доказывают, что SQL действительно выполняется в PostgreSQL,
а RabbitMQ действительно доставляет сообщения.

В интеграционные тесты вынесены только стыки с реальными зависимостями:

| Тест | Что проверяет | Зависимости |
|---|---|---|
| `CardRepositoryIT` | создание/чтение карты, конфликт PAN, повторное использование PAN после `DELETED` | PostgreSQL, Flyway |
| `LimitUsageRepositoryIT` | `INSERT ... ON CONFLICT` и накопление лимитов | PostgreSQL |
| `TransactionLoggerDlqIT` | poison message уходит в DLQ, следующее валидное сообщение обрабатывается | PostgreSQL, RabbitMQ |
| `TransactionChainIT` | сквозной проход  | PostgreSQL, RabbitMQ, WireMock, четыре сервиса |

Пример: `upsertLimitUsage` был моком в практике 4, а здесь - реальный тест:
`LimitUsageRepositoryIT` выполняет тот же запрос на PostgreSQL.

## 2. Persistence-checklist

| Проверка | Где покрыта |
|---|---|
| Round-trip | `CardRepositoryIT.shouldCreateAndReadCardWithoutFieldLoss` |
| Ограничения целостности | дубль активной карты и переиспользование PAN после `DELETED` в `CardRepositoryIT` |
| Миграции на чистой БД | `CardRepositoryIT`: пустой PostgreSQL, Flyway V5.1–V5.8 |
| Диалектный SQL | `LimitUsageRepositoryIT`: `INSERT ... ON CONFLICT` |
| Транзакционность | тест не оборачивает сценарий в `@Transactional`: данные реально коммитятся, а `upsertLimitUsage` выполняется отдельной транзакцией через `TransactionTemplate` |

## 3. Эксперимент с H2

H2 проверял локально, в код проекта не добавлял. Результаты:

- **Flyway на H2.** Миграции Card Management применились до V5.8, на
  `CREATE UNIQUE INDEX uk_cards_pan ... WHERE cards.status != 'DELETED'`
  H2 вернул `SQL State 42000: Syntax error`. Схема на H2 не совпадает с продовой.
- **Flyway выключен, схему строит Hibernate.** Из трёх тестов `CardRepositoryIT`
  прошли round-trip и запрет дубля активной карты, а переиспользование PAN после
  `DELETED` упало с `PanCollisionException`. Hibernate создаёт обычный уникальный
  индекс по PAN, а не частичный, поэтому две проверки дали бы ложный зелёный.

Вывод: H2 не проверяет реальные миграции, частичный уникальный индекс.
Поэтому интеграционные тесты работают только на PostgreSQL в Testcontainers.

## 4. Изоляция и воспроизводимость

- **Реальные зависимости.** PostgreSQL и RabbitMQ поднимаются через Testcontainers.
  H2 не используется.
- **Статические контейнеры.** В каждом тесте контейнеры объявлены `static` и
  создаются один раз на класс.
- **Самостоятельный сквозной тест.** `TransactionChainIT` не зависит от заранее
  запущенного Compose-стенда.
- **WireMock только для unmanaged-зависимостей.** BIN Lookup и Merchant Acquirer
  заменены заглушками. Стабы создаются в `@BeforeEach`.
- **DLQ как в Switch.** Тестовая топология повторяет DLX/DLQ и TTL 60 секунд из
  production-конфигурации; DLQ читается сразу после доставки poison message.
- **Очистка перед тестом.** Данные удаляются в `@BeforeEach`, а не после теста.
  В DB-тестах используется `TRUNCATE`, очереди очищаются через `purgeQueue`.
- **Уникальные ключи.** PAN, STAN и RRN генерируются счётчиками, поэтому тесты
  не конфликтуют при повторных запусках.
- **Асинхронность.** Ожидания выполняются через Awaitility, без `Thread.sleep`.

## 5. Диаграмма цепочки

```mermaid
flowchart LR
    T["TransactionChainIT"] -->|"POST /api/cards"| C["Card Management · real"]
    T -->|"POST /api/internal/route"| S["Switch · real"]
    S -->|"POST /api/internal/authorize"| A["Authorization · real"]
    A -->|"карта и резерв"| C
    A -->|"GET /api/bin/400000"| B["BIN Lookup · unmanaged · WireMock"]
    S -->|"POST /api/simulator/merchant/fee"| M["Merchant Acquirer · unmanaged · WireMock"]
    S -->|"smp.transactions / transaction.log"| Q["RabbitMQ · managed · Testcontainers"]
    Q -->|"transaction-log"| L["Transaction Logger · real"]
    C -->|"cards, reservations"| P["PostgreSQL · managed · Testcontainers"]
    A -->|"limit_usage"| P
    L -->|"transactions"| P
    T -.->|"JDBC-проверки"| P
```

## 6. Запуск

```bash
mvn -f services/pom.xml -P integration-tests clean verify
```

Workflow `.github/workflows/integration-tests.yml` запускает `mvn verify`
дважды подряд.

**Локальный результат:**
Оба полных прогона профиля завершились успешно.
