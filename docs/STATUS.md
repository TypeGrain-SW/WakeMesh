# STATUS

Единственный редактор: оркестратор. Обновлено 2026-12-31.

**Текущая цель:** M1, автономный будильник на одном планшете. Remote нет, push не выполняется.

## Среда

- Windows 11, JDK 23, Gradle 9.9.4 (wrapper с SHA-256), Android SDK 37.0, 31 GiB RAM, свободно около 6. Не больше трёх сборок одновременно.
- Стенд: P = SM-S948B, TAB-1 и TAB-2 = SM-X130, все API 37. Назначение B/O владелец не выбрал.
- **Устройствами пользуется проект SmartAIKeyboard** (указание владельца 2026-12-31). Любая команда adb на них только после согласия той сессии. Запрос отправлен, ответа нет.
- AVD `SmartKbd_API36` чужой. Для WakeMesh нужен отдельный эмулятор.
- `gradlew --stop` не запускать: команда останавливает демоны Gradle других проектов на этом компьютере.

## Этапы

| Этап | Зависит от | Статус | Доказательства / блокер |
|---|---|---|---|
| M0 | — | RUNNING | A00, A01 приняты, ждёт A02 |
| M1 | M0 | PENDING | Приёмка требует планшет и согласование со SmartAIKeyboard |
| M2 | M1 | PENDING | |
| M3 | M2 | PENDING | Семь реальных ночей |
| M4 | M3 | PENDING | |
| M5 | M3 | PENDING | Нужен staging Cloudflare |
| M6 | M3, для PASS M4 и M5 | PENDING | |
| M7 | M3 | PENDING | 12 ч на батарее |
| M8 | M7 | PENDING | |
| M9 | M8 | PENDING | |
| M10 | M6, M8 | PENDING | |
| M11 | функции релиза | PENDING | |
| M12 | стабильный WM/1 | PENDING | Нужно оборудование ESP32-S3 |

## Задачи

| ID | Зависит от | Исполнитель | Пути | Статус | Доказательства / следующее действие |
|---|---|---|---|---|---|
| A00 | — | оркестратор | корень, app (каркас), CI, ADR-001 | PASS | `:domain:test :protocol:test :simulator:test :app:lintDebug :app:assembleDebug`: успешно, 3 теста, 0 замечаний lint. CI на GitHub не запускался |
| A01 | — | субагент | tools/device-audit, docs/hardware | PASS | self-test 13 OK, серийных номеров в файлах 0. Пробы возможностей из приложения NOT-RUN |
| A02 | A00 | субагент | protocol | RUNNING | |
| A03 | A00 | субагент | domain, кроме publicapi | RUNNING | Первым публикует типы для A04 и A08 |
| A05 | A00 | субагент | app/src/**/ui, строки ресурсов | RUNNING | |
| A04 | A03 (типы) | — | runtime-android | PENDING | |
| A06 | A02 | — | security | PENDING | |
| A07 | A03, A04, A06 | — | runtime, AIDL, манифест | PENDING | |
| A08 | A02, A03 | — | simulator | PENDING | |
| A09 | A02, A06 | — | transport | PENDING | |
| A10 | A05, A07–A09 | — | интеграция | PENDING | |

## Приёмочные сценарии

T01–T20: NOT-RUN.

## Допущения

- applicationId `dev.wakemesh.app`, временный до релиза.
- targetSdk 36, переход на 37 до начала M2 ([ADR-001](adr/001-sdk-and-modules.md)).
