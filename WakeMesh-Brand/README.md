# WakeMesh · One alarm. Every room.

Скопируйте каталог WakeMesh-Brand в корень репозитория. Для размещения шапки достаточно подкаталога github. Вставьте блок в корневой README.md.

```html
<picture>
  <source media="(prefers-color-scheme: dark)" srcset="./WakeMesh-Brand/github/readme-dark.png">
  <img src="./WakeMesh-Brand/github/readme-light.png" width="100%" alt="WakeMesh — One alarm. Every room.">
</picture>
```

- GitHub Social Preview — github/social-dark.png или social-light.png, 1280 × 640. Аватар — github/avatar.png, 1024 × 1024. Баннеры README — 1600 × 540.
- logo — прозрачный знак и горизонтальная подпись. night на тёмном фоне, day на светлом, white и ink для монохромной печати. Текст в SVG переведён в контуры. Не растягивать. Свободное поле вокруг знака — не менее диаметра солнца.
- Android — перенести содержимое android/res в app/src/main/res, сохранив свои ресурсы. В application укажите android:icon="@mipmap/ic_wakemesh" и при необходимости android:roundIcon="@mipmap/ic_wakemesh". Варианты API 26 и 33, старые плотности mdpi–xxxhdpi. Для themed icons используйте compileSdk 33+. Проверьте сборку и маски на устройстве. android/play-store.png — квадрат 512 × 512.
- ui — SVG currentColor на сетке 24, для Android доступны одноимённые drawable ic_wm_*.xml. Задавайте tint в интерфейсе. overview — лист образцов.
- web — favicon.ico, favicon.svg и PNG. В мелких размерах увеличены зазоры.
- Палитра — #071329, #12EFC1, #FFB51B, #F5FBFF. На светлом фоне используйте #00796E и #CA6400. Типографика Manrope и Inter.
