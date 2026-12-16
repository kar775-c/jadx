#!/usr/bin/env bash
set -euo pipefail

SCRIPT_PATH="$(readlink -f "$0" 2>/dev/null || echo "$0")"
APP_DIR="$(cd "$(dirname "$SCRIPT_PATH")" && pwd)"
PORT="${1:-${JADX_PORT:-8765}}"

# Останавливаем уже запущенный экземпляр jadx-web на этом же порту, чтобы не получать "Address already in use"
stop_existing() {
  local pids=""
  if command -v pgrep >/dev/null 2>&1; then
    pids="$(pgrep -f "jadx-mobile/server\.py.*--port ${PORT}(\$|[[:space:]])" 2>/dev/null || true)"
  else
    pids="$(ps -eo pid,args 2>/dev/null | awk -v p="--port ${PORT}" '/jadx-mobile\/server\.py/ && index($0, p) {print $1}' || true)"
  fi
  if [ -n "$pids" ]; then
    echo "[jadx-web] Найден запущенный процесс на порту ${PORT} (PID: ${pids//$'\n'/ }), перезапуск..."
    kill $pids 2>/dev/null || true
    for _ in 1 2 3 4 5 6 7 8 9 10; do
      local alive=0
      for pid in $pids; do
        if kill -0 "$pid" 2>/dev/null; then
          alive=1
        fi
      done
      [ "$alive" -eq 0 ] && break
      sleep 0.2
    done
    for pid in $pids; do
      kill -9 "$pid" 2>/dev/null || true
    done
  fi
}

# Если запущено из обычного Termux без установленного openjdk, прозрачно делегируем в proot-distro ubuntu
if ! command -v java >/dev/null 2>&1; then
  if command -v proot-distro >/dev/null 2>&1; then
    echo "[jadx-web] Java не найдена в Termux, запуск через proot-distro ubuntu..."
    exec proot-distro login ubuntu --shared-tmp -- bash "$APP_DIR/start.sh" "$PORT"
  else
    echo "ERROR: Java не найдена. Установите OpenJDK (pkg install openjdk-17) или запустите в proot-distro ubuntu."
    exit 1
  fi
fi

stop_existing

PYTHON_BIN="$(command -v python3 || echo /usr/bin/python3)"
chmod +x "$APP_DIR/server.py" "$APP_DIR/jadx/bin/jadx"

echo "========================================="
echo "  JADX Mobile Web GUI"
echo "  URL: http://127.0.0.1:${PORT}"
echo "  Остановка: Ctrl+C"
echo "========================================="

# Попытка автоматически открыть браузер на Android, если запущено интерактивно
if [ -z "${JADX_NO_OPEN:-}" ] && command -v termux-open-url >/dev/null 2>&1; then
  (sleep 1 && termux-open-url "http://127.0.0.1:${PORT}" >/dev/null 2>&1) &
fi

exec "$PYTHON_BIN" "$APP_DIR/server.py" --host 127.0.0.1 --port "$PORT"
