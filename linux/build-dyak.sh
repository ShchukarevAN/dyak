#!/usr/bin/env bash
set -euo pipefail

ROOT=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
SOURCE=$(cd -- "$ROOT/../common" && pwd)
cd "$SOURCE"

if ! command -v cargo >/dev/null 2>&1; then
  echo "Не найден Rust/Cargo. Установите Rust 1.88+ и повторите запуск." >&2
  exit 1
fi

APPMAGETOOL=${APPMAGETOOL:-appimagetool}
TOOL_DIR="${HOME}/Среды разработки/AppImageKit"
if ! command -v "$APPMAGETOOL" >/dev/null 2>&1; then
  if [[ "$APPMAGETOOL" != "appimagetool" ]]; then
    echo "Не найдена указанная команда APPMAGETOOL: $APPMAGETOOL" >&2
    exit 1
  fi

  TOOL_PATH="$TOOL_DIR/appimagetool-x86_64.AppImage"
  TOOL_URL="https://github.com/AppImage/appimagetool/releases/download/continuous/appimagetool-x86_64.AppImage"
  if [[ ! -x "$TOOL_PATH" ]]; then
    if ! command -v curl >/dev/null 2>&1 && ! command -v wget >/dev/null 2>&1; then
      echo "Не найден curl или wget для загрузки appimagetool в $TOOL_DIR." >&2
      exit 1
    fi
    mkdir -p "$TOOL_DIR"
    PART_PATH="$TOOL_PATH.part"
    rm -f "$PART_PATH"
    echo "Загружаю appimagetool в $TOOL_DIR"
    if command -v curl >/dev/null 2>&1; then
      curl --fail --location --retry 3 --output "$PART_PATH" "$TOOL_URL"
    else
      wget --tries=3 --output-document="$PART_PATH" "$TOOL_URL"
    fi
    if [[ ! -s "$PART_PATH" ]]; then
      echo "Загрузка appimagetool не создала исполняемый файл." >&2
      rm -f "$PART_PATH"
      exit 1
    fi
    chmod 0755 "$PART_PATH"
    mv -f "$PART_PATH" "$TOOL_PATH"
  fi
  APPMAGETOOL="$TOOL_PATH"
fi
APPMAGETOOL_PATH=$(command -v "$APPMAGETOOL")
mkdir -p "$TOOL_DIR/tmp"
export TMPDIR="$TOOL_DIR/tmp"

if [[ "$APPMAGETOOL_PATH" == *.AppImage ]]; then
  if [[ ! -x "$TOOL_DIR/squashfs-root/AppRun" ]]; then
    echo "Распаковываю appimagetool в $TOOL_DIR"
    (
      cd "$TOOL_DIR"
      APPIMAGE_EXTRACT_AND_RUN=1 "$APPMAGETOOL_PATH" --appimage-extract
    )
  fi
  APPMAGETOOL="$TOOL_DIR/squashfs-root/AppRun"
fi
export APPMAGETOOL

APPIMAGE_RUNTIME_FILE=${APPIMAGE_RUNTIME_FILE:-"$TOOL_DIR/runtime-x86_64"}
if [[ ! -s "$APPIMAGE_RUNTIME_FILE" ]]; then
  RUNTIME_OFFSET=$("$APPMAGETOOL_PATH" --appimage-offset 2>/dev/null || true)
  if [[ ! "$RUNTIME_OFFSET" =~ ^[0-9]+$ ]]; then
    echo "Не удалось получить AppImage runtime из appimagetool. Укажите APPIMAGE_RUNTIME_FILE." >&2
    exit 1
  fi
  RUNTIME_PART="$APPIMAGE_RUNTIME_FILE.part"
  echo "Извлекаю AppImage runtime в $APPIMAGE_RUNTIME_FILE"
  head -c "$RUNTIME_OFFSET" "$APPMAGETOOL_PATH" > "$RUNTIME_PART"
  if [[ ! -s "$RUNTIME_PART" ]]; then
    echo "Не удалось извлечь AppImage runtime." >&2
    rm -f "$RUNTIME_PART"
    exit 1
  fi
  chmod 0755 "$RUNTIME_PART"
  mv -f "$RUNTIME_PART" "$APPIMAGE_RUNTIME_FILE"
fi
export APPIMAGE_RUNTIME_FILE

export CARGO_TARGET_DIR="$ROOT/build-cache"
# Keep local usernames and build-machine paths out of strings embedded by rustc.
export RUSTFLAGS="${RUSTFLAGS:-} --remap-path-prefix=${HOME}=/home/dyak"
cargo build --locked --release --bin dyak
install -Dm755 "$CARGO_TARGET_DIR/release/dyak" "$ROOT/dyak"
strip --strip-debug "$ROOT/dyak" 2>/dev/null || true
echo "Готово: $ROOT/dyak"

VERSION=$(sed -n 's/^version = "\([^"]*\)"/\1/p' "$SOURCE/Cargo.toml" | head -n1)
if [[ -z "$VERSION" ]]; then
  echo "Не удалось определить версию Дьяка из common/Cargo.toml" >&2
  exit 1
fi
OUTPUT="$ROOT/Dyak-${VERSION}-linux-x86_64.AppImage"
rm -f "$OUTPUT"
bash "$SOURCE/packaging/appimage/build.sh"
install -Dm755 "$SOURCE/target/Dyak-${VERSION}-linux-x86_64.AppImage" "$OUTPUT"
echo "Готово: $OUTPUT"
