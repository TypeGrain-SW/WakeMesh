# ADR-001: версии SDK, UI toolkit и состав модулей

Дата 2026-12-31. Статус: принято, minSdk и UI toolkit временные до измерений M1.

## Контекст

Все три устройства стенда работают на Android 17 / API 37 ([матрица](../hardware/device-matrix.md)). На планшетах 3,67 GiB RAM, доступно около 1,1 GiB.

## Решение

| Параметр | Значение | Причина |
|---|---|---|
| minSdk | 33 | Не нужны старые ветки Bluetooth, Wi-Fi через геолокацию и BiometricPrompt. Старых API на стенде нет, поддержать их без проверки нельзя |
| targetSdk | 37 | Стенд работает на API 37. Фоновый звук [разрешён](https://developer.android.com/about/versions/17/changes/bg-audio) сервису звонка, потому что это `USAGE_ALARM` и есть право `USE_EXACT_ALARM`. С `SCHEDULE_EXACT_ALARM` система глушит звонок ([ADR-006](006-core-process-and-ipc.md)). Доступ к локальной сети запрашивает экран «Устройства» в начале сопряжения (#14) |
| compileSdk | 37.1 | Требуют Compose 1.13.1 и новее. На поведение приложения не влияет, его задаёт targetSdk |
| Байткод | Java 17 | Собирается JDK 17+, проверено на 23, в CI 21 |
| UI | Compose, временно | Решение подтвердить замером первого кадра, PSS и плавности на планшете. При провале перейти на Android Views |
| Модули | domain, protocol, channel, simulator (JVM); runtime-android, app (Android) | RFC §5. Остальные выделять при появлении зависимостей |

Без Android SDK или с `-Pwakemesh.jvmOnly=true` settings подключает только JVM-модули. Правки схем сопровождаются тестом потребителя. Публичный DTO `dev.wakemesh.domain.publicapi` содержит только поля белого списка, набор полей закреплён тестом.

## Последствия и откат

API 33–36 проверяются только в эмуляторе. Снижение minSdk возможно до первого релиза, потребует веток разрешений из [матрицы](../hardware/permissions-matrix.md) и `java.time` desugaring ниже 26. Замена UI toolkit затрагивает только `app`.
