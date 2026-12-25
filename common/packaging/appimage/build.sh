#!/usr/bin/env bash
set -euo pipefail
ROOT=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/../.." && pwd)
VERSION=$(sed -n 's/^version = "\([^"]*\)"/\1/p' "$ROOT/Cargo.toml" | head -n1)
if [[ -z "$VERSION" ]]; then
  echo "Не удалось определить версию Дьяка из Cargo.toml" >&2
  exit 1
fi
APPDIR=${ROOT}/target/appimage/Dyak.AppDir
TARGET_DIR=${CARGO_TARGET_DIR:-$ROOT/target}
APPMAGETOOL=${APPMAGETOOL:-appimagetool}
APPIMAGE_RUNTIME_FILE=${APPIMAGE_RUNTIME_FILE:-}
if [[ ! -s "$APPIMAGE_RUNTIME_FILE" ]]; then
  echo "Не найден AppImage runtime. Укажите APPIMAGE_RUNTIME_FILE." >&2
  exit 1
fi
rm -rf "$APPDIR"
install -d "$APPDIR/usr/bin"
install -d "$APPDIR/usr/share/icons/hicolor/256x256/apps"
install -d "$APPDIR/usr/share/dyak"
install -m 0755 "$TARGET_DIR/release/dyak" "$APPDIR/usr/bin/dyak"
install -m 0755 "$ROOT/packaging/appimage/AppRun" "$APPDIR/AppRun"
install -m 0755 "$ROOT/scripts/dyak-tray.py" "$APPDIR/usr/bin/dyak-tray"
install -m 0644 "$ROOT/calibration-phrases.txt" "$APPDIR/usr/share/dyak/calibration-phrases.txt"
install -m 0644 "$ROOT/packaging/appimage/io.github.gigatype.desktop" "$APPDIR/io.github.dyak.desktop"
install -m 0644 "$ROOT/packaging/icons/hicolor/256x256/apps/io.github.dyak.png" \
  "$APPDIR/usr/share/icons/hicolor/256x256/apps/io.github.dyak.png"
install -m 0644 "$ROOT/packaging/icons/hicolor/256x256/apps/io.github.dyak.png" \
  "$APPDIR/io.github.dyak.png"
APPIMAGE_EXTRACT_AND_RUN=1 APPIMAGETOOL_RUNTIME_FILE="$APPIMAGE_RUNTIME_FILE" \
  "$APPMAGETOOL" "$APPDIR" "$ROOT/target/Dyak-${VERSION}-linux-x86_64.AppImage"
