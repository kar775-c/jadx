#!/usr/bin/env bash
set -euo pipefail

# Автоустановщик JADX Mobile для Termux (запускается из APK или вручную)
STAGE_DIR="${1:-/sdcard/Download/.jadx-mobile-setup}"
APP_DIR="/data/data/com.termux/files/home/jadx-mobile"
JADX_VER="1.5.7"
JADX_URL="https://github.com/skylot/jadx/releases/download/v${JADX_VER}/jadx-${JADX_VER}.zip"
PORT="${2:-8765}"

echo "[install 10%] Подготовка каталога $APP_DIR..."
mkdir -p "$APP_DIR/static" "$APP_DIR/projects" "$APP_DIR/uploads"

if [ -d "$STAGE_DIR" ]; then
  echo "[install 25%] Копирование файлов сервера и интерфейса из APK..."
  [ -f "$STAGE_DIR/server.py" ] && cp -f "$STAGE_DIR/server.py" "$APP_DIR/server.py"
  [ -f "$STAGE_DIR/DexPatcher.java" ] && cp -f "$STAGE_DIR/DexPatcher.java" "$APP_DIR/DexPatcher.java"
  [ -f "$STAGE_DIR/index.html" ] && cp -f "$STAGE_DIR/index.html" "$APP_DIR/static/index.html"
  [ -f "$STAGE_DIR/start.sh" ] && cp -f "$STAGE_DIR/start.sh" "$APP_DIR/start.sh"
  [ -f "$STAGE_DIR/jadx-cli.sh" ] && cp -f "$STAGE_DIR/jadx-cli.sh" "$APP_DIR/jadx-cli.sh"
  chmod +x "$APP_DIR/server.py" "$APP_DIR/start.sh" "$APP_DIR/jadx-cli.sh"
fi

echo "[install 40%] Проверка Python и утилит в Termux..."
if ! command -v python3 >/dev/null 2>&1 || ! command -v curl >/dev/null 2>&1 || ! command -v unzip >/dev/null 2>&1; then
  pkg update -y || true
  pkg install -y python curl unzip
fi

echo "[install 55%] Проверка Java (OpenJDK или proot-distro ubuntu)..."
HAS_JAVA=0
if command -v java >/dev/null 2>&1; then
  HAS_JAVA=1
elif command -v proot-distro >/dev/null 2>&1 && [ -d "/data/data/com.termux/files/usr/var/lib/proot-distro/installed-rootfs/ubuntu" ]; then
  HAS_JAVA=1
  echo "[install 60%] Используется существующий proot-distro ubuntu с Java."
fi

if [ "$HAS_JAVA" -eq 0 ]; then
  echo "[install 60%] Установка openjdk-17 в Termux..."
  pkg update -y || true
  pkg install -y openjdk-17
fi

if [ ! -x "$APP_DIR/jadx/bin/jadx" ]; then
  echo "[install 75%] Скачивание официального JADX v${JADX_VER} с GitHub..."
  TMP_ZIP="$APP_DIR/jadx-${JADX_VER}.zip"
  curl -fL --retry 3 -o "$TMP_ZIP" "$JADX_URL"
  mkdir -p "$APP_DIR/jadx"
  unzip -o -q "$TMP_ZIP" -d "$APP_DIR/jadx"
  rm -f "$TMP_ZIP"
  chmod +x "$APP_DIR/jadx/bin/jadx"
else
  echo "[install 80%] Официальный JADX уже установлен: $APP_DIR/jadx/bin/jadx"
fi

echo "[install 90%] Создание команд jadx-web и jadx..."
if [ -d "/data/data/com.termux/files/usr/bin" ]; then
  ln -sf "$APP_DIR/start.sh" "/data/data/com.termux/files/usr/bin/jadx-web"
  ln -sf "$APP_DIR/jadx-cli.sh" "/data/data/com.termux/files/usr/bin/jadx"
fi

echo "[install 100%] Установка завершена! Запуск сервера на порту ${PORT}..."
export JADX_NO_OPEN=1
exec bash "$APP_DIR/start.sh" "$PORT"
