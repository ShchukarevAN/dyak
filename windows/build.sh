#!/usr/bin/env bash
set -euo pipefail

ROOT=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
SOURCE=$(cd -- "$ROOT/../common" && pwd)
TARGET=x86_64-pc-windows-msvc
VERSION=$(sed -n 's/^version = "\([^"]*\)"/\1/p' "$SOURCE/Cargo.toml" | head -n1)
if [[ -z "$VERSION" ]]; then
    echo "Не удалось определить версию Дьяка из common/Cargo.toml" >&2
    exit 1
fi
OUTPUT="$ROOT/Dyak-${VERSION}-windows-x86_64.exe"
BUILD_TMP="$ROOT/build-temp"
CARGO_TARGET_DIR="$ROOT/build-cache"

for command in cargo rustc clang lld-link cmake; do
    if ! command -v "$command" >/dev/null 2>&1; then
        echo "Не найдена команда '$command'. См. windows/README.md — раздел подготовки Linux." >&2
        exit 1
    fi
done

if ! cargo xwin --version >/dev/null 2>&1; then
    echo "Не установлен cargo-xwin." >&2
    echo "Выполните: cargo install cargo-xwin --locked" >&2
    exit 1
fi

# MSVC library names are case-insensitive on Windows, while lld-link resolves
# them on Linux through a case-sensitive filesystem. Some dependencies request
# the canonical mixed-case names, but cargo-xwin stores lowercase filenames.
XWIN_BASE="${XWIN_CACHE_DIR:-${XDG_CACHE_HOME:-${HOME}/.cache}/cargo-xwin}"
cargo xwin cache xwin --xwin-arch x86_64
SDK_LIB="$XWIN_BASE/xwin/sdk/lib/um/x86_64"
for pair in "directml.lib:DirectML.lib" "pathcch.lib:PathCch.lib"; do
    source_name=${pair%%:*}
    link_name=${pair##*:}
    if [[ ! -f "$SDK_LIB/$source_name" ]]; then
        echo "В SDK cargo-xwin отсутствует $source_name: $SDK_LIB" >&2
        exit 1
    fi
    ln -sfn "$source_name" "$SDK_LIB/$link_name"
done

cd "$SOURCE"
mkdir -p "$BUILD_TMP"
export TMPDIR="$BUILD_TMP"
export CARGO_TARGET_DIR
# Keep local usernames and build-machine paths out of strings embedded by rustc.
export RUSTFLAGS="${RUSTFLAGS:-} --remap-path-prefix=${HOME}=/home/dyak"
if command -v rustup >/dev/null 2>&1 \
    && rustup target list --installed 2>/dev/null | grep -qx "$TARGET"; then
    cargo xwin build --locked --release --target "$TARGET" --bin dyak-windows
else
    RUST_LIBRARY="$(rustc --print sysroot)/lib/rustlib/src/rust/library"
    if [[ ! -d "$RUST_LIBRARY" ]]; then
        echo "Не найдены исходники стандартной библиотеки Rust." >&2
        echo "Без rustup установите их командой: sudo pacman -S --needed rust-src" >&2
        exit 1
    fi
    echo "Windows rust-std будет собрана из системного пакета rust-src."
    RUSTC_BOOTSTRAP=1 cargo xwin build \
        -Z build-std=std,panic_abort \
        --locked --release --target "$TARGET" --bin dyak-windows
fi
install -Dm755 "$CARGO_TARGET_DIR/$TARGET/release/dyak-windows.exe" "$OUTPUT"
strip --strip-debug "$OUTPUT" 2>/dev/null || true

if command -v file >/dev/null 2>&1; then
    file "$OUTPUT"
fi
echo "Готово: $OUTPUT"
