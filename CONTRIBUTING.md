# Как вести работу

Требования к коду и надёжности: [AGENTS.md](AGENTS.md). Спецификация: [RFC 0001](WakeMesh-RFC-0001-RU.md).

## Где что лежит

| Что | Где |
|---|---|
| Этапы M0–M12 | [Milestones](https://github.com/TypeGrain-SW/WakeMesh/milestones) |
| Работа, ошибки, решения | [Issues](https://github.com/TypeGrain-SW/WakeMesh/issues) |
| Статус этапов и доказательства | [docs/STATUS.md](docs/STATUS.md), `docs/verification/` |
| Архитектурные решения | [docs/adr](docs/adr) |
| Изменения для пользователя | [CHANGELOG.md](CHANGELOG.md) |

## Порядок

1. Найдите или создайте issue с критерием готовности и этапом.
2. Создайте ветку от свежего `main`: `feat/12-short-name`, `fix/…`, `docs/…`, `test/…`, `chore/…`. Число: номер issue.
3. Коммиты и заголовок PR пишите по-английски в формате [Conventional Commits](https://www.conventionalcommits.org/): `fix(runtime): keep a journal that was not merged`.
4. Откройте PR по шаблону. `Closes #12` закроет issue после слияния. Если остаётся испытание на устройстве, пишите `Refs #12` и не закрывайте issue.
5. Для слияния нужны зелёный CI, ревью текущей ревизии и ответы на все замечания. Прямой push в `main` запрещён.
6. PR сливается одним коммитом (squash). Исходная ветка сохраняется.

Этап закрывается, когда выполнены его критерии из RFC §20.2 и записаны доказательства. Закрытые issues сами по себе этап не закрывают.

## Проверка перед PR

```bash
./gradlew :domain:test :protocol:test :channel:test :delivery:test :simulator:test \
  :runtime-android:testDebugUnitTest :app:testDebugUnitTest \
  :runtime-android:lintDebug :app:lintDebug :app:assembleDebug
```

Для изменений в `cloud/worker`:

```bash
cd cloud/worker && npm ci --ignore-scripts && npm run check && npm test
```

Инструментальные тесты запускайте только на явно выбранном тестовом устройстве.

## Версии

[SemVer](https://semver.org/lang/ru/), до 1.0 совместимость не обещана. Тег `vX.Y.0` ставится после закрытия этапа. Публикация в магазине: только по решению владельца.

## Лицензия

Проект распространяется по [PolyForm Noncommercial 1.0.0](LICENSE). Отправляя изменение, вы соглашаетесь распространять его на тех же условиях.
