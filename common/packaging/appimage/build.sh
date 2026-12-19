#!/usr/bin/env bash
set -euo pipefail
ROOT=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/../.." && pwd)
APPDIR=${ROOT}/target/appimage/Dyak.AppDir
rm -rf "$APPDIR"
install -d "$APPDIR/usr/bin"
install -d "$APPDIR/usr/share/icons/hicolor/256x256/apps"
install -m 0755 "$ROOT/target/release/dyak" "$APPDIR/usr/bin/dyak"
install -m 0755 "$ROOT/packaging/appimage/AppRun" "$APPDIR/AppRun"
install -m 0644 "$ROOT/packaging/appimage/io.github.gigatype.desktop" "$APPDIR/io.github.dyak.desktop"
install -m 0644 "$ROOT/packaging/icons/hicolor/256x256/apps/io.github.dyak.png" \
  "$APPDIR/usr/share/icons/hicolor/256x256/apps/io.github.dyak.png"
install -m 0644 "$ROOT/packaging/icons/hicolor/256x256/apps/io.github.dyak.png" \
  "$APPDIR/io.github.dyak.png"
appimagetool "$APPDIR" "$ROOT/target/Dyak-x86_64.AppImage"
