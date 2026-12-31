# Матрица устройств стенда

Снимок 2026-12-31, задача A01. Источник, если не указано иное: `tools/device-audit/device_audit.py --all-authorized`. Уровень заряда, температура и свободная память меняются, это значения на момент опроса.

P назначен владельцем. Какой планшет станет B, а какой O, не решено, поэтому они названы TAB-1 и TAB-2. В скрипте P виден как `PHONE-1`.

| Факт | P | TAB-1 | TAB-2 | Источник |
|---|---|---|---|---|
| Модель | SM-S948B (Galaxy S26 Ultra) | SM-X130 (Galaxy Tab A11 Wi-Fi) | SM-X130 (Galaxy Tab A11 Wi-Fi) | `ro.product.model`; торговое имя от владельца |
| Android / API | 17 / 37 | 17 / 37 | 17 / 37 | `ro.build.version.release`, `.sdk` |
| One UI | 9.0 | 9.0 | 9.0 | `ro.build.version.oneui` |
| Обновление безопасности | 2026-12-05 | 2026-11-05 | 2026-11-05 | `ro.build.version.security_patch` |
| SoC | SM8850 | MT8781V/NA | MT8781V/NA | `ro.soc.model` |
| ABI | arm64-v8a | arm64-v8a, armeabi-v7a, armeabi | arm64-v8a, armeabi-v7a, armeabi | `ro.product.cpu.abilist` |
| RAM всего | 14,72 GiB | 3,67 GiB | 3,67 GiB | `/proc/meminfo` MemTotal |
| RAM доступно | 6,3 GiB | 1,1 GiB | 1,2 GiB | `/proc/meminfo` MemAvailable |
| Признак low RAM | UNKNOWN | UNKNOWN | UNKNOWN | `ro.config.low_ram` не задан |
| Экран, px / density | 1080×2340 / 450 | 800×1340 / 213 | 800×1340 / 213 | `wm size`, `wm density` |
| Экран, dp | 384×832, sw384 | 601×1007, sw601 | 601×1007, sw601 | расчёт px·160/density |
| Диагональ | 6,9″ | 8,7″ | 8,7″ | расчёт по xDpi/yDpi из `dumpsys display` |
| Шифрование | пофайловое | пофайловое | пофайловое | `ro.crypto.type=file` |
| Безопасная блокировка настроена | да | да | да | `dumpsys lock_settings`, только да/нет |
| Google Play services | 26.50.31 | 26.49.65 | 26.49.34 | `dumpsys package com.google.android.gms` |

## Батарея и температура

| Факт | P | TAB-1 | TAB-2 | Источник |
|---|---|---|---|---|
| Уровень | 84% | 100% | 98% | `dumpsys battery` |
| Питание | беспроводное, не заряжается | AC, full | AC, не заряжается | там же |
| Технология | Li-ion | Li-ion | Li-ion | там же |
| Charge counter | 4237 mAh | 2490 mAh | 2440 mAh | там же |
| Оценка полной ёмкости | 5043 mAh | 2490 mAh | 2490 mAh | расчёт counter / уровень |
| Ёмкость по batterystats | 5000 mAh | 2490 mAh | 2490 mAh | `dumpsys batterystats` |
| Температура батареи | 36,0 °C | 29,4 °C | 29,2 °C | `dumpsys battery` |
| Температура корпуса (skin) | 36,7 °C | 34,7 °C | 30,5 °C | `dumpsys thermalservice` |
| Тепловой статус | none | none | none | там же |
| `protect_battery` | 1 | 1 | 1 | `settings list global` |
| `battery_protection_threshold` | 85 | 80 | 80 | там же |
| `battery_protection_recharge_level` | 95 | 95 | 95 | там же |

- **Ёмкость планшетов противоречива.** Прошивка сообщает 2490 mAh, а Samsung и каталоги указывают для Tab A11 около 5100 mAh ([пример для LTE-версии](https://www.samsung.com/ae/tablets/galaxy-tab-a/galaxy-tab-a11-silver-64gb-sm-x135gzsamea)). Источники прошивки могут быть связаны между собой, поэтому совпадение двух чисел ничего не доказывает. Реальная ёмкость UNKNOWN.
- **Предел заряда не подтверждён.** Порог планшетов 80, а заряд 98–100%. Возможно, их зарядили до включения защиты. Смысл значения `protect_battery=1` Samsung не документирует. У P 84% без зарядки при пороге 85 согласуется с работающим пределом.

## Возможности

| Возможность | P | TAB-1 | TAB-2 | Источник |
|---|---|---|---|---|
| BLE | заявлено | заявлено | заявлено | `pm list features` |
| BLE advertising | UNKNOWN | UNKNOWN | UNKNOWN | нужен вызов API из приложения |
| Wi-Fi Direct | заявлено | заявлено | заявлено | `pm list features` |
| Wi-Fi Aware | заявлено | UNSUPPORTED | UNSUPPORTED | `pm list features` |
| Отпечаток | Class 3 | UNSUPPORTED | UNSUPPORTED | features; `dumpsys biometric`, strength 15 |
| Лицо | Class 2 | Class 2 | Class 2 | features; `dumpsys biometric`, strength 255 |
| Камера, в том числе фронтальная | заявлено | заявлено | заявлено | `pm list features` |
| Микрофон | заявлено | заявлено | заявлено | `pm list features` |
| Освещённость | есть | есть | есть | features и `dumpsys sensorservice` |
| Акселерометр | есть | есть | есть | features и `dumpsys sensorservice` |
| Приближение | есть | UNSUPPORTED | UNSUPPORTED | features; у P также `sensorservice` |
| Телефония | заявлено | UNSUPPORTED | UNSUPPORTED | `pm list features` |
| Device admin | заявлено | заявлено | заявлено | `pm list features` |

Значения 15 и 255 соответствуют `BIOMETRIC_STRONG` и `BIOMETRIC_WEAK` ([справочник](https://developer.android.com/reference/android/hardware/biometrics/BiometricManager.Authenticators)). UNSUPPORTED значит, что прошивка не заявляет feature.
