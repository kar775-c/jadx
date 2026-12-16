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

- **Гибридный APK с двумя режимами работы (переключение кнопкой `⚙` в 1 нажатие):**
  - **Режим Termux / OpenJDK (рекомендуется):** использует полноценный официальный `JADX 1.5.7` на OpenJDK JVM (до 4 ГБ RAM — без ограничений Android ART при деобфускации и работе с тяжёлыми APK). Внутри APK встроен **1-тап автоустановщик** окружения Termux (`install-termux.sh`).
  - **Автономный режим (встроенный ART, без Termux):** встроенный движок `jadx-core 1.5.6` + 7 плагинов ввода (`DEX`, `Smali`, `Java`, `XAPK`, `APKM`, `AAB`, `RenameMappings`) в изолированном процессе `:engine` (без Swing, размер APK ~5.4 МБ).
- **Редактирование файлов и пересборка APK:**
  - Встроенный редактор любого текстового файла (`✏️ Редакт.` / `💾 Сохранить` / `Ctrl+S`).
  - Кнопка **`Smali`** на любом `.java`-классе извлекает точный `.smali` из исходного APK через `baksmali` для 100% надёжного редактирования.
  - Кнопка **`🔨 APK`** пересобирает изменённые `.smali`, `.java` (`javac + D8`) и `resources/assets/` обратно в копию APK, патчит классы в DEX через `DexPatcher`, выравнивает (`zipalign`) и подписывает (`apksigner` v2/v3) с сохранением готового APK в `/sdcard/Download/`.
- **Мобильный IDE-интерфейс внутри APK (`WebView`):**
  - Декомпиляция **установленных приложений** в 1 нажатие, системный выборщик файлов, браузер `/sdcard`, дерево пакетов, подсветка синтаксиса Java/Kotlin/XML, предпросмотр изображений, глобальный поиск (`Aa` / `Regex`) и экспорт проекта в `.zip`.

---

## Установка (APK)

1. Скачайте последний `JadxMobile.apk` со страницы **[Releases](https://github.com/kar775-c/jadx/releases/latest)**.
2. Установите APK на устройство с **Android 8.0+ (API 26+)**.
3. Выберите режим:
   - **Termux / OpenJDK** — полная мощность, деобфускация крупных APK и пересборка APK (с встроенной кнопкой установки окружения в 1 тап).
   - **Автономный режим (ART)** — запуск без Termux.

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
