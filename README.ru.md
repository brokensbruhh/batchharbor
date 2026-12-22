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

Нужны Java 17+, Spring Boot 4.2 (Spring MVC) и PostgreSQL или MySQL.

В Maven Central артефактов пока нет — сначала соберите их локально:

```shell
./mvnw install -DskipTests
# Windows PowerShell:
.\mvnw.cmd install -DskipTests
```

```xml
<dependency>
  <groupId>io.github.brokensbruhh</groupId>
  <artifactId>batchharbor-spring-boot-starter</artifactId>
  <version>0.1.0</version>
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

## Возможности

- **Поиск зависших джоб** по пульсу серверов.
- **Разбор падений:** корневая причина, упавший шаг (включая свёрнутые партиции), счётчики чтения/записи, параметры и прошлые попытки на одном экране.
- **Безопасный перезапуск:** единые правила на сервере, предупреждения о рисках и блокировка в БД против двойного клика.
- **Журнал действий:** кто, когда, какое действие выполнил и с какой причиной.
- **Мягкая остановка перед выкатом** (`batchharbor.shutdown.stop-jobs=true`), чтобы джобы не оставались в `STARTED` при деплое.

Подробные настройки, ограничения и сравнение с аналогами — в [README.md](README.md). Архитектурные заметки и результаты экспериментов — в [docs/adr](docs/adr).

## Лицензия

[Apache 2.0](LICENSE). Независимый проект, не связан с командой Spring.
