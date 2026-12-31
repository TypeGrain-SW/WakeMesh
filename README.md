<picture>
  <source media="(prefers-color-scheme: dark)" srcset="./WakeMesh-Brand/github/readme-dark.png">
  <img src="./WakeMesh-Brand/github/readme-light.png" width="100%" alt="WakeMesh — One alarm. Every room.">
</picture>

# WakeMesh

[![CI](https://github.com/TypeGrain-SW/WakeMesh/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/TypeGrain-SW/WakeMesh/actions/workflows/ci.yml)
[![License: PolyForm Noncommercial](https://img.shields.io/badge/license-PolyForm%20Noncommercial%201.0.0-00796E)](LICENSE)

Распределённый будильник для Android без обязательного сервера. Спецификация: [RFC 0001](WakeMesh-RFC-0001-RU.md). Состояние работ: [docs/STATUS.md](docs/STATUS.md). Планы: [этапы](https://github.com/TypeGrain-SW/WakeMesh/milestones) и [задачи](https://github.com/TypeGrain-SW/WakeMesh/issues). Участие: [CONTRIBUTING.md](CONTRIBUTING.md), правила: [AGENTS.md](AGENTS.md), уязвимости: [SECURITY.md](SECURITY.md).

## Сборка

Нужен JDK 17+. Для Android-модулей нужны Android SDK с platform 37.1 и путь к нему в `ANDROID_HOME` или `local.properties`. В Windows используйте `gradlew.bat`.

```bash
# JVM-модули и симулятор, Android SDK не нужен
./gradlew -Pwakemesh.jvmOnly=true :domain:test :protocol:test :channel:test :delivery:test :simulator:test

# Полная проверка
./gradlew :domain:test :protocol:test :channel:test :delivery:test :simulator:test :app:lintDebug :app:assembleDebug
```

APK: `app/build/outputs/apk/debug/app-debug.apk`. Инструментальные тесты `:app:connectedDebugAndroidTest` запускайте только на явно выбранном тестовом устройстве (`ANDROID_SERIAL`).

## Модули

| Путь | Содержание |
|---|---|
| `domain` | Чистый Kotlin: модель, календарь, автомат, публичный DTO |
| `protocol` | WM/1: `.proto`, валидаторы, fixtures |
| `channel` | Защита связи: шифрование и подпись сообщений WM/1, TLS с закреплёнными ключами, обмен при сопряжении |
| `simulator` | Виртуальные узлы и сценарии |
| `runtime-android` | Хранение, планировщик, звук, Core |
| `app` | Интерфейс и итоговый манифест |
| `tools/device-audit` | Опрос стенда в режиме чтения |
| `tools/device-tests` | Беззвучные испытания на устройстве |

## Лицензия

[PolyForm Noncommercial License 1.0.0](LICENSE): использовать, изменять и распространять код можно только в некоммерческих целях.
