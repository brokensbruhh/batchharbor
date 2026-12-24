# BatchHarbor

Веб-консоль для Spring Batch: разбор падений, поиск зависших запусков и безопасный перезапуск.

[In English](README.md)

![Восстановление и перезапуск джобы после падения узла](docs/images/incident.gif)

Подключается к приложению на Spring Boot одной зависимостью.

Если сервер падает посреди работы джобы, Spring Batch этого не замечает: запуск навсегда остаётся в `STARTED`, и перезапустить его нельзя. BatchHarbor отслеживает пульс узлов, помечает запуски замолчавшего сервера как `STUCK` и даёт безопасно их восстановить и продолжить с последнего сохранённого чанка.

## Быстрый старт (демо)

Нужен Docker.

```shell
git clone https://github.com/brokensbruhh/batchharbor.git
cd batchharbor
docker compose up --build
```

Откройте <http://localhost:8080>, логин и пароль — `operator` (или `viewer` для просмотра без прав на действия). Джоба упавшего контейнера переходит в `STUCK` через минуту.

## Подключение

Нужны Java 17+, Spring Boot 4.0-4.2 (Spring MVC) и PostgreSQL или MySQL.

Добавьте стартер из Maven Central:

```xml
<dependency>
  <groupId>io.github.brokensbruhh</groupId>
  <artifactId>batchharbor-spring-boot-starter</artifactId>
  <version>0.2.0</version>
</dependency>
```

```yaml
batchharbor:
  schema:
    initialize: true   # создаст таблицы BATCHHARBOR_*
  actions:
    enabled: true      # включает действия; нужен Spring Security и роль BATCHHARBOR_OPERATOR
```

Консоль открывается по пути `/batchharbor`. Без `actions.enabled=true` она работает в режиме только для чтения. При подключённом Spring Security для просмотра требуется роль `BATCHHARBOR_VIEWER`.

## Что умеет

- Находит зависшие джобы по пульсу узлов: если сервер замолчал, его активные запуски помечаются как `STUCK`.
- Собирает разбор падения на одном экране: корневая причина, упавший шаг (включая свёрнутые партиции), счётчики чтения/записи, параметры и прошлые попытки.
- Проверяет действия на сервере, предупреждает о рисках неидемпотентного перезапуска и защищает от двойного клика блокировкой в БД.
- Ведёт журнал действий: кто, когда, что запустил и с какой причиной.
- Умеет мягко останавливать джобы перед выкатом (`batchharbor.shutdown.stop-jobs=true`), чтобы они не оставались в `STARTED` при деплое.

Подробные настройки, ограничения и сравнение с аналогами — в [README.md](README.md). Архитектурные заметки и результаты экспериментов — в [docs/adr](docs/adr).

## Лицензия

[Apache 2.0](LICENSE). Независимый проект, не связан с командой Spring.
