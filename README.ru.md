# BatchHarbor

Веб-консоль для Spring Batch: разбор падений, поиск зависших запусков и безопасный перезапуск.

[![CI](https://github.com/brokensbruhh/batchharbor/actions/workflows/ci.yml/badge.svg)](https://github.com/brokensbruhh/batchharbor/actions/workflows/ci.yml)
[![Maven Central](https://img.shields.io/maven-central/v/io.github.brokensbruhh/batchharbor-spring-boot-starter)](https://central.sonatype.com/artifact/io.github.brokensbruhh/batchharbor-spring-boot-starter)
[![License](https://img.shields.io/badge/license-Apache--2.0-blue)](LICENSE.txt)

[In English](README.md)

![Восстановление и перезапуск джобы после падения узла](docs/images/incident.gif)

Подключается к приложению на Spring Boot одной зависимостью. Лазить в таблицы `BATCH_*` руками больше не нужно.

Если сервер падает посреди работы джобы, Spring Batch этого не замечает: запуск навсегда остаётся в `STARTED`, и перезапустить его нельзя. BatchHarbor следит за пульсом узлов, помечает запуски замолчавшего сервера как `STUCK` и даёт безопасно их восстановить и продолжить с последнего сохранённого чанка.

## Быстрый старт (демо)

Нужен Docker.

```shell
git clone https://github.com/brokensbruhh/batchharbor.git
cd batchharbor
docker compose up --build
```

Откройте <http://localhost:8080>, логин и пароль: `operator` / `operator` (или `viewer` / `viewer`, если нужен только просмотр). В демо уже есть завершённые, упавшие, остановленные и работающие джобы. Один контейнер специально падает, и через минуту его джоба становится `STUCK`.

Можно и без Docker, нужен только JDK 17+. PostgreSQL запустится сам на порту `15432`:

```shell
./mvnw spring-boot:test-run -pl batchharbor-demo -am
# Windows PowerShell:
.\mvnw.cmd spring-boot:test-run -pl batchharbor-demo -am
```

## Скриншоты

| Разбор падения и развёрнутые партиции | Журнал действий | Мобильная версия (375px) |
|---|---|---|
| ![Детали упавшего партиционированного шага](docs/images/run-partitions.png) | ![Журнал действий](docs/images/audit-log.png) | ![Мобильный интерфейс консоли](docs/images/mobile.png) |

## Подключение

Нужны Java 17+, Spring Boot 4.0-4.2 (Spring MVC) и PostgreSQL или MySQL. С другой базой приложение не запустится. Если в тестах у вас H2, поставьте для них `batchharbor.enabled=false`.

Бесплатные обновления Spring Boot 4.0 заканчиваются 31 декабря 2026 года. BatchHarbor 0.3.x с ним ещё работает, а для 0.4.0 понадобится 4.1 или новее.

Добавьте стартер из Maven Central:

```xml
<dependency>
  <groupId>io.github.brokensbruhh</groupId>
  <artifactId>batchharbor-spring-boot-starter</artifactId>
  <version>0.3.1</version>
</dependency>
```

Для Gradle:

```kotlin
implementation("io.github.brokensbruhh:batchharbor-spring-boot-starter:0.3.1")
```

Для локальной разработки включите создание таблиц:

```yaml
batchharbor:
  schema:
    initialize: true   # создаст таблицы BATCHHARBOR_NODE, BATCHHARBOR_EXECUTION_NODE, BATCHHARBOR_AUDIT
```

Запустите приложение и откройте `/batchharbor`. Сначала там можно только смотреть. Кнопки `stop`, `restart`, `recover` и `abandon` включаются отдельно:

```yaml
batchharbor:
  actions:
    enabled: true      # нужен Spring Security
```

Если Spring Security подключён, для просмотра нужна роль `BATCHHARBOR_VIEWER`, для действий - `BATCHHARBOR_OPERATOR`. Чтобы попробовать у себя на компьютере, дайте роль стандартному пользователю Spring Boot:

```yaml
spring:
  security:
    user:
      name: admin
      password: admin
      roles: BATCHHARBOR_OPERATOR
```

В самом Spring Security роль называется с приставкой: `ROLE_BATCHHARBOR_OPERATOR`. `hasRole` и `roles(...)` добавляют её сами, а роли из JWT часто приходят без неё или с `SCOPE_`. `RoleHierarchy` не учитывается.

Для Flyway и Liquibase есть готовые скрипты: [PostgreSQL](batchharbor-core/src/main/resources/io/github/brokensbruhh/batchharbor/schema-postgresql.sql) и [MySQL](batchharbor-core/src/main/resources/io/github/brokensbruhh/batchharbor/schema-mysql.sql). Если история запусков большая, добавьте индексы из [docs/sql](docs/sql).

Несколько приложений могут работать с одной базой, если у каждого свой `spring.batch.jdbc.table-prefix`. BatchHarbor хранит свои таблицы рядом: для `ORDERS_BATCH_` это `ORDERS_BATCHHARBOR_NODE` и так далее. Если создаёте их скриптом, впишите туда свой префикс. Только в именах индексов (`BATCHHARBOR_IX_...`) не указывайте схему: база такого не принимает. Другой префикс задаётся в `batchharbor.schema.table-prefix`.

Стартер нужен и на воркерах без веб-сервера. Иначе консоль не узнает, живы ли они.

Spring Batch 6 может хранить джобы в памяти: так бывает, если в приложении есть класс с `@EnableBatchProcessing`, но без `@EnableJdbcJobRepository`, или класс, который наследует `DefaultBatchConfiguration`. Тогда показывать нечего, консоль не включится и напишет об этом в лог. С MongoDB то же самое.

## Что умеет

- Находит зависшие джобы по пульсу узлов: если сервер замолчал, его активные запуски помечаются как `STUCK`.
- Собирает разбор падения на одном экране: корневая причина, упавший шаг (включая свёрнутые партиции), счётчики чтения/записи, параметры и прошлые попытки.
- Проверяет действия на сервере, предупреждает о рисках неидемпотентного перезапуска и защищает от двойного клика блокировкой в БД.
- Ведёт журнал действий: кто, когда, что запустил и с какой причиной.
- Умеет мягко останавливать джобы перед выкатом (`batchharbor.shutdown.stop-jobs=true`), чтобы они не оставались в `STARTED` при деплое.

На базе со 100 000 запусков и 1 000 000 шагов список и страница запуска открываются за 35-45 мс, если добавлены индексы из [docs/sql](docs/sql). [Как измеряли](docs/adr/0003-reading-metadata.md).

## Мониторинг

Если в приложении есть Micrometer, появятся метрики. Главные две: `batchharbor.executions.stuck` (сколько джоб зависло) и `batchharbor.nodes.alive` (сколько узлов живо). Полный список в [README.md](README.md#monitoring).

Обе берутся из общей базы, и все узлы отдают одно и то же число. Поэтому в алерте нужен `max`, а не `sum`:

```promql
max(batchharbor_executions_stuck) > 0
```

С Actuator появится проверка `batchHarbor`. Она становится `DOWN`, когда узел не может записать свой пульс или прочитать базу. Зависшие джобы видны в деталях, но статус не меняют. Если все соединения с базой заняты, проверка ответит за полсекунды и покажет последние известные числа. Стандартная проверка `db` из Spring Boot в этом случае ждёт свободное соединение. Выключить `batchHarbor` можно настройкой `management.health.batchharbor.enabled=false`.

## Безопасность

- Действия по умолчанию выключены, а без Spring Security не включатся вообще.
- Значения параметров с `password`, `secret`, `token`, `key`, `authorization`, `cookie` в имени скрываются, в том числе в текстах ошибок и в журнале. Ещё скрываются пароли в адресах, подписи временных ссылок (Azure, Amazon S3, Google Cloud), JWT и заголовки `Authorization` и `Cookie`. Свои слова можно добавить в `batchharbor.masking.additional-keys`. Поймать всё так нельзя, поэтому не кладите секреты в параметры джоб.
- Без Spring Security консоль увидит любой, кто может открыть приложение.
- Скрипты и шрифты лежат внутри JAR, наружу консоль ничего не запрашивает.

Все настройки, ограничения и сравнение с аналогами - в [README.md](README.md). Как это устроено и что показали тесты - в [docs/adr](docs/adr).

## Лицензия

[Apache 2.0](LICENSE.txt). Независимый проект, не связан с командой Spring.
