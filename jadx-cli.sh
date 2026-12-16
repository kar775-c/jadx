#!/usr/bin/env bash
set -euo pipefail

SCRIPT_PATH="$(readlink -f "$0" 2>/dev/null || echo "$0")"
APP_DIR="$(cd "$(dirname "$SCRIPT_PATH")" && pwd)"
JADX_BIN="$APP_DIR/jadx/bin/jadx"

if ! command -v java >/dev/null 2>&1; then
  if command -v proot-distro >/dev/null 2>&1; then
    exec proot-distro login ubuntu --shared-tmp -- "$JADX_BIN" "$@"
  else
    echo "ERROR: Java не найдена. Установите OpenJDK (pkg install openjdk-17) или запустите в proot-distro ubuntu."
    exit 1
  fi
fi

exec "$JADX_BIN" "$@"
