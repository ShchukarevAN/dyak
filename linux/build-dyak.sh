#!/usr/bin/env bash
set -euo pipefail

ROOT=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
SOURCE=$(cd -- "$ROOT/../common" && pwd)
cd "$SOURCE"

if ! command -v cargo >/dev/null 2>&1; then
  echo "Не найден Rust/Cargo. Установите Rust 1.88+ и повторите запуск." >&2
  exit 1
fi

export CARGO_TARGET_DIR="$ROOT/build-cache"
cargo build --locked --release --bin dyak
install -Dm755 "$CARGO_TARGET_DIR/release/dyak" "$ROOT/dyak"
echo "Готово: $ROOT/dyak"
