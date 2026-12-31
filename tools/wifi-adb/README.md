# Постоянный Wi-Fi adb на тестовом устройстве

Перезагрузка закрывает порт 5555 и выключает «Отладку по Wi-Fi». Здесь две части, которые возвращают связь без кабеля:

- `adb-keeper` — помощник на устройстве. После загрузки включает «Отладку по Wi-Fi», больше ничего не делает. В состав WakeMesh не входит.
- `wifi_adb.py` — скрипт на ПК. Находит случайный порт отладки в сети, подключается и снова открывает 5555.

Проверено на SM-X130, Android 17 (API 37), platform-tools 37.0.3: порт вернулся меньше чем за минуту после загрузки, до ввода PIN. ПК уже был авторизован по USB, новое сопряжение не понадобилось. Другие устройства и версии не проверены, первую перезагрузку делайте с подключённым кабелем.

## Установка, один раз

Нужны JDK 17+, Android build-tools 36.0.0 и платформа 36.

```bash
python -I tools/wifi-adb/adb-keeper/build.py
adb -s "$SERIAL" install -r tools/wifi-adb/adb-keeper/build/adb-keeper.apk
adb -s "$SERIAL" shell pm grant dev.wakemesh.adbkeeper android.permission.WRITE_SECURE_SETTINGS
adb -s "$SERIAL" shell am start -W -n dev.wakemesh.adbkeeper/.StartActivity
```

Последняя команда обязательна: пока приложение ни разу не запущено, Android не сообщает ему о загрузке. Если устройство спросит о сети, выберите «Всегда разрешать в этой сети».

## После перезагрузки или обрыва

```bash
python -I tools/wifi-adb/wifi_adb.py "$ADDRESS" --wait 120
```

## Риск и откат

Отладка остаётся включённой постоянно. Используйте только на тестовых устройствах в доверенной сети.

```bash
adb -s "$SERIAL" uninstall dev.wakemesh.adbkeeper
adb -s "$SERIAL" shell settings put global adb_wifi_enabled 0
```
