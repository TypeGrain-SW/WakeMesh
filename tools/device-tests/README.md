# Испытания на устройстве

Сценарии T06, T07, T08 и T11 для debug-сборки. Нужны Python 3.9+, `adb` и английский язык на устройстве. Сигнал всегда беззвучный: без подтверждённого режима `SILENT` или `RAMP` скрипт останавливается. На Android 17 каждая проверка звонка также требует, чтобы система не заглушила проигрыватель.

Запускайте только на явно выбранном тестовом устройстве. Каждая проверка, кроме `state` и `private`, добавляет будильник и требует, чтобы других впереди не было. При погашенном экране Wi-Fi может отключиться, поэтому `ring` надёжнее запускать по USB.

```bash
./gradlew :app:assembleDebug
adb -s "$SERIAL" install -r app/build/outputs/apk/debug/app-debug.apk
adb -s "$SERIAL" shell pm grant dev.wakemesh.app.debug android.permission.POST_NOTIFICATIONS

python tools/device-tests/device_tests.py processes -s "$SERIAL"
```

| Проверка | Сценарий | Экран до запуска | После |
|---|---|---|---|
| `processes` | T06 | разблокирован | разблокирован |
| `dark` | T06: гибель Core при выключенном экране | разблокирован | заблокирован |
| `moved` | Перенос на более позднее время после Stop | разблокирован | разблокирован |
| `unlocked` | Без разрешения «Поверх других приложений»: звонок поверх рабочего стола рядом с другим уведомлением приложения: уведомление возвращается, касание открывает Stop и Snooze | разблокирован | разблокирован |
| `over_app` | С этим разрешением: экран звонка открывается поверх другого приложения, после «Домой» возвращается, Stop работает | разблокирован | разблокирован |
| `service` | Отказ `startForeground`: звонок повторяет попытку, звук возвращается | разблокирован | разблокирован |
| `permissions` | T07 | разблокирован | разблокирован |
| `private` | T11 и звонок при открытом личном экране, PIN в переменной `WM_PIN` | разблокирован | разблокирован |
| `foreign` | T11: отмена PIN, чужой Intent и ссылка ничего не раскрывают | разблокирован | разблокирован |
| `rotation` | T11: поворот не открывает и не сохраняет сессию. Меняет поворот экрана, запускать на эмуляторе с `WM_PIN` | разблокирован | разблокирован |
| `talkback` | T20: TalkBack называет Snooze и Stop и нажимает их. Только эмулятор | разблокирован | заблокирован |
| `ring` | T11, Stop и Snooze на блокировке | любой | заблокирован |
| `ramp` | T18: звонок в фоне поднимает громкость будильника до максимума и возвращает прежнюю. Проигрыватель беззвучен, громкость и аудиофокус настоящие | любой | заблокирован |
| `lock` | T11: экран звонка открывается рядом с другим уведомлением приложения, после «Домой» и «Назад» возвращается на блокировку | любой | заблокирован |
| `reboot` | T08, нужен USB | любой | до первой разблокировки |
| `state` | состояние Core | любой | без изменений |

После `reboot` разблокируйте устройство и вызовите `state`: `playing=0 other=0` означает, что звонок не повторился.

Для `talkback` нужен образ `google_apis_playstore` и один раз включённый подробный журнал: настройки TalkBack → Advanced settings → Developer settings → Log output level → VERBOSE. В журнал попадает весь озвученный текст, поэтому на настоящем устройстве проверка не запускается.

PIN, серийные номера и адреса в репозиторий не записывать.

Инструментальные тесты на выбранном устройстве:

```bash
./gradlew :app:assembleDebugAndroidTest :runtime-android:assembleDebugAndroidTest
adb -s "$SERIAL" install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb -s "$SERIAL" install -r runtime-android/build/outputs/apk/androidTest/debug/runtime-android-debug-androidTest.apk
adb -s "$SERIAL" shell am instrument -w dev.wakemesh.runtime.test/androidx.test.runner.AndroidJUnitRunner
adb -s "$SERIAL" shell am instrument -w dev.wakemesh.app.debug.test/androidx.test.runner.AndroidJUnitRunner
```
