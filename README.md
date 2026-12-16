# JADX Mobile

[![Based on skylot/jadx](https://img.shields.io/badge/fork%20of-skylot%2Fjadx-38bdf8)](https://github.com/skylot/jadx)
[![License: Apache-2.0](https://img.shields.io/badge/License-Apache%202.0-green.svg)](LICENSE)

**JADX Mobile** — неофициальный мобильный Android-форк (автономный APK + мобильный веб-интерфейс) оригинального декомпилятора **[skylot/jadx](https://github.com/skylot/jadx)** от **kar775** на базе официальной библиотеки `jadx-core 1.5.6` и 7 input-плагинов.

> **Важно / Disclaimer:** Это неофициальный Android-форк / порт, основанный на оригинальном **[skylot/jadx](https://github.com/skylot/jadx)** и распространяемый под лицензией **Apache License 2.0**. Все права на движок декомпиляции JADX принадлежат [Skylot](https://github.com/skylot/jadx) и контрибьюторам JADX.
>
> **Основные отличия от оригинального JADX:**
> - Убраны десктопные Swing/AWT-зависимости (`jadx-gui`, `Res9patchStreamDecoder`), добавлена сборка `jadx-core 1.5.6` + 7 input-плагинов в автономный Android APK (без Termux/proot).
> - Добавлен встроенный Android-клиент (экран первичной установки, изолированный процесс `:engine` с Foreground Service, локальный HTTP-сервер, `WebView`-интерфейс и выбор установленных приложений).
> - Добавлен опциональный лёгкий Python Web GUI для Termux.

---

## Скриншоты

<table>
  <tr>
    <td align="center"><b>1. Встроенный установщик</b></td>
    <td align="center"><b>2. Дерево пакетов и код</b></td>
    <td align="center"><b>3. Установленные APK и деобфускация</b></td>
  </tr>
  <tr>
    <td><img src="docs/screenshots/installer.jpg" alt="Экран установщика JADX Mobile" width="260" /></td>
    <td><img src="docs/screenshots/editor.jpg" alt="Редактор кода и дерево пакетов JADX Mobile" width="260" /></td>
    <td><img src="docs/screenshots/apps.jpg" alt="Выбор приложений и декомпиляция в JADX Mobile" width="260" /></td>
  </tr>
</table>

---

## Возможности

- **Полностью автономный APK (без Termux, Python и proot):**
  - Встроенный движок `jadx-core 1.5.6` + 7 плагинов ввода: **DEX, Smali, Java, XAPK, APKM, AAB, RenameMappings** (без десктопных Swing-зависимостей — размер APK всего ~5.3 МБ).
  - Встроенный экран первичной установки и запуска + полноэкранный мобильный IDE-интерфейс внутри `WebView`.
  - Встроенный локальный HTTP-сервер (`127.0.0.1`) в Android Foreground Service (`dataSync`), чтобы система не прерывала декомпиляцию в фоне.
  - Декомпиляция **установленных на телефоне приложений** в 1 нажатие, выбор файлов через системный проводник Android (работает без разрешений на хранилище) или через встроенный файловый браузер `/sdcard`.
  - Дерево пакетов со сворачиванием (`com.example.app`), вкладки файлов, подсветка синтаксиса Java/Kotlin/XML, предпросмотр изображений, быстрый поиск по файлу и по всему проекту (поддержка `Aa` и `Regex`), экспорт проекта в `.zip`.
- **Опциональный режим Termux Web GUI (`server.py`, `start.sh`):**
  - Лёгкий zero-dependency Python 3 сервер для запуска консольного JADX в Termux.

---

## Установка (APK)

1. Скачайте последний `JadxMobile.apk` со страницы **[Releases](https://github.com/kar775-c/jadx/releases/latest)**.
2. Установите APK на устройство с **Android 8.0+ (API 26+)**.
3. При первом запуске нажмите **«Установить и открыть JADX»** — приложение распакует интерфейс во внутреннюю память, проверит встроенные плагины и сразу откроет IDE.

---

## Сборка из исходников

Сборка выполняется без Gradle (через `javac`, Google `D8`, `aapt`, `zipalign`, `apksigner`):

```bash
# 1. Скачать D8 (r8.jar), android-34.jar и чистые JAR-зависимости jadx-core 1.5.6 с Maven Central / Google Maven
bash apk/fetch-deps.sh

# 2. Собрать и подписать JadxMobile.apk
bash apk/build.sh
```

> Примечание: при локальной сборке `build.sh` автоматически создаёт локальный `apk/debug.keystore` (игнорируется в `.gitignore`). Для релизных сборок используйте собственный keystore и **никогда не добавляйте его в git**.

---

## Структура проекта

```text
jadx-mobile/
├── apk/
│   ├── AndroidManifest.xml
│   ├── fetch-deps.sh                 # Загрузка D8, android-34.jar и модулей jadx 1.5.6
│   ├── build.sh                      # Сборка DEX (D8), упаковка ресурсов и подпись APK
│   ├── assets/www/index.html         # Встроенный мобильный веб-интерфейс
│   ├── res/                          # Иконка и тема приложения
│   └── src/com/jadxmobile/app/
│       ├── MainActivity.java         # Экран установщика, WebView, AndroidBridge
│       ├── JadxServerService.java    # Foreground Service для фоновой декомпиляции
│       ├── EmbeddedJadxServer.java   # Встроенный локальный HTTP/1.1 API сервер
│       └── JadxEngine.java           # Обёртка над jadx-core 1.5.6 + 7 плагинов
├── server.py                         # Опциональный Python-сервер для Termux
├── start.sh                          # Скрипт запуска для Termux
├── jadx-cli.sh                       # CLI-обёртка для Termux
├── static/index.html                 # Веб-интерфейс для Termux-режима
├── LICENSE                           # Apache License 2.0
└── NOTICE                            # Уведомления об авторских правах JADX и библиотек
```

---

## Лицензия и благодарности

Проект распространяется под лицензией **Apache License 2.0** (см. [LICENSE](LICENSE) и [NOTICE](NOTICE)).

Огромное спасибо автору **[Skylot](https://github.com/skylot/jadx)** и всем разработчикам оригинального JADX!
