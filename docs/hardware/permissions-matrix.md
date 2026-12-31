# Матрица разрешений

Для функций RFC §12, §13 и §17 при targetSdk 37. Сверено с документацией 2026-12-31. Это план: манифест здесь не меняется, права добавляются вместе с функцией (AGENTS §4). «Манифест» значит, что запроса пользователю нет.

## M1: автономная станция

| Функция | Разрешение | С API | Выдача | Поведение и отказ |
|---|---|---|---|---|
| Точный сигнал, отклонённый вариант | `SCHEDULE_EXACT_ALARM` | 31 | Специальный доступ в настройках. [Не выдан при новой установке](https://developer.android.com/develop/background-work/services/alarms/schedule) | Проверять `canScheduleExactAlarms()`. При отзыве приложение останавливается, точные сигналы удаляются. После выдачи приходит broadcast, план ставится заново. При targetSdk 37 звонок в фоне беззвучен ([ADR-006](../adr/006-core-process-and-ipc.md)) |
| Точный сигнал, `setAlarmClock` и звук в фоне | `USE_EXACT_ALARM` | 33 | Автоматически, отозвать нельзя | Ограничено правилами Google Play: приложение-будильник, заявить при публикации |
| Уведомления | `POST_NOTIFICATIONS` | 33 | [Runtime](https://developer.android.com/develop/ui/views/notifications/notification-permission), изначально выключены | FGS работает и без него, но его уведомления нет в шторке |
| Экран звонка поверх блокировки | `USE_FULL_SCREEN_INTENT` | 29 | Манифест. С API 34 [Play может отозвать](https://source.android.com/docs/core/permissions/fsi-limits) у приложений без звонков и будильников | Проверять `canUseFullScreenIntent()`, открыть `ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT`. При отказе показать заметное уведомление |
| Экран звонка поверх другого приложения | `SYSTEM_ALERT_WINDOW` | 23 | Манифест и выключатель «Поверх других приложений» | Проверять `Settings.canDrawOverlays()`, открыть `ACTION_MANAGE_OVERLAY_PERMISSION`. При отказе остаётся уведомление с Stop и Snooze |
| Сервис звонка | `FOREGROUND_SERVICE` и право типа | 28 / 34 | Манифест | Тип выбрать ниже |
| Восстановление после загрузки | `RECEIVE_BOOT_COMPLETED` | 1 | Манифест | Нужно для `BOOT_COMPLETED` и [`LOCKED_BOOT_COMPLETED`](https://developer.android.com/privacy-and-security/direct-boot) |
| Вибрация, короткое удержание CPU | `VIBRATE`, `WAKE_LOCK` | 1 | [Манифест](https://developer.android.com/reference/android/Manifest.permission) | Wake lock только с таймаутом |
| Системная авторизация | `USE_BIOMETRIC` | 28 | Манифест | `DEVICE_CREDENTIAL` отдельно и вместе с STRONG [полноценно с API 30](https://developer.android.com/reference/androidx/biometric/BiometricPrompt.PromptInfo.Builder) |

`setShowWhenLocked`, `setTurnScreenOn` и роль `ROLE_HOME` отдельного разрешения в манифесте не требуют. Роль подтверждает пользователь.

### Тип сервиса для звонка

| Тип | За | Против |
|---|---|---|
| `mediaPlayback` | [Условий во время работы нет](https://developer.android.com/develop/background-work/services/fgs/service-types), назначение понятно | Нельзя запустить из `BOOT_COMPLETED` |
| `systemExempted` | Разрешён приложениям с `SCHEDULE_EXACT_ALARM` или `USE_EXACT_ALARM`, нет в списке запретов `BOOT_COMPLETED` | Без права точных сигналов система бросает исключение |

Предложение: `mediaPlayback`, запуск из receiver точного сигнала. Точный сигнал входит в [исключения для запуска FGS из фона](https://developer.android.com/develop/background-work/services/fgs/restrictions-bg-start). Окончательно решить в ADR после пробы на API 37.

## M2–M4: связь

| Функция | Разрешение | С API | Выдача | Поведение и отказ |
|---|---|---|---|---|
| Сокеты | `INTERNET`, `ACCESS_NETWORK_STATE` | 1 | Манифест | Базовые права сети |
| LAN и NSD | `ACCESS_LOCAL_NETWORK` | 37 | [Runtime, группа «Устройства поблизости»](https://developer.android.com/privacy-and-security/local-network-permission) | Нужно и для исходящих, и для входящих соединений. При отказе TCP обычно завершается таймаутом, UDP даёт `EPERM`. Ручной адрес тоже не работает |
| Постоянная связь | `FOREGROUND_SERVICE_CONNECTED_DEVICE` | 34 | Манифест | Дополнительно [нужно одно из условий](https://developer.android.com/develop/background-work/services/fgs/service-types): например, `CHANGE_WIFI_STATE` в манифесте или выданный `BLUETOOTH_CONNECT` |
| QR при сопряжении | `CAMERA` | 1 | Runtime | Только на P, в момент сканирования. При отказе ручной путь |
| BLE | `BLUETOOTH_SCAN`, `BLUETOOTH_CONNECT`, `BLUETOOTH_ADVERTISE` | 31 | [Runtime, та же группа](https://developer.android.com/develop/connectivity/bluetooth/bt-permissions) | При отказе LAN или облако |
| BLE до API 31 | `BLUETOOTH`, `BLUETOOTH_ADMIN`, `ACCESS_FINE_LOCATION` с `maxSdkVersion=30` | до 30 | Геолокация runtime | Не нужны при minSdk 31 и выше |
| Wi-Fi Direct | `NEARBY_WIFI_DEVICES`, `ACCESS_WIFI_STATE`, `CHANGE_WIFI_STATE` | 33 / 1 | [Первое runtime](https://developer.android.com/develop/connectivity/wifi/wifi-permissions) | Для поиска должна быть включена геолокация в системе |
| Wi-Fi Direct до API 33 | `ACCESS_FINE_LOCATION` с `maxSdkVersion=32` | до 32 | Runtime | Не нужна при minSdk 33 |

- **Одна группа.** Если пользователь уже выдал одно право из «Устройств поблизости», остальные выдаются без нового окна. Интерфейс всё равно объясняет каждую функцию.
- **`neverForLocation`.** RFC §11 использует близость BLE для вывода «дома», поэтому для `BLUETOOTH_SCAN` флаг ставить нельзя без отдельного решения. Без флага для сканирования нужна `ACCESS_FINE_LOCATION`. Для Wi-Fi Direct флаг допустим, только если P2P не участвует в Presence.

## M6 и M8: отложено

| Функция | Разрешение | С API | Выдача | Поведение и отказ |
|---|---|---|---|---|
| Геозоны | `ACCESS_FINE_LOCATION`, затем `ACCESS_BACKGROUND_LOCATION` | 1 / 29 | Runtime. С API 30 фоновый доступ [включают на экране настроек](https://developer.android.com/develop/sensors-and-location/location/permissions/background) | Два отдельных шага. При отказе ручной режим |
| Камера как датчик | `CAMERA`, `FOREGROUND_SERVICE_CAMERA` | 1 / 34 | Runtime и манифест | [Только while-in-use](https://developer.android.com/develop/background-work/services/fgs/restrictions-bg-start): из фона и после загрузки не запускать |
| Микрофон | `RECORD_AUDIO`, `FOREGROUND_SERVICE_MICROPHONE` | 1 / 34 | Runtime и манифест | То же |

## Не запрашивать

- `ACCESS_NOTIFICATION_POLICY`: с targetSdk 35 приложение [не может ослабить чужой DND](https://developer.android.com/about/versions/15/behavior-changes-15), только добавить своё правило. Состояние режима читается без разрешения.
- `SYSTEM_ALERT_WINDOW`: для звонка есть full-screen intent.
- `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`: сначала измерить связь без исключения. Сам сигнал от него не зависит.
