#!/usr/bin/env bash
set -euo pipefail

case "${1:-}" in
  on)
    systemctl --user enable --now dyak.service
    echo "Автозапуск Дьяка включён."
    ;;
  off)
    systemctl --user disable --now dyak.service
    echo "Автозапуск Дьяка выключен."
    ;;
  status)
    systemctl --user is-enabled dyak.service 2>/dev/null || true
    systemctl --user --no-pager status dyak.service 2>/dev/null || true
    ;;
  *)
    echo "Использование: $0 {on|off|status}" >&2
    exit 2
    ;;
esac
