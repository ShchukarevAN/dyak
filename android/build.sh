#!/usr/bin/env bash
set -euo pipefail

ROOT=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
VERSION=$(sed -n 's/^version = "\([^"]*\)"/\1/p' "$ROOT/../common/Cargo.toml" | head -n1)
if [[ -z "$VERSION" ]]; then
    echo "Не удалось определить версию Дьяка из common/Cargo.toml" >&2
    exit 1
fi
DEV_ROOT=${DYAK_ANDROID_DEV_ROOT:-${HOME}/Среды разработки}
DOWNLOADS=$DEV_ROOT/Архивы
SDK=$DEV_ROOT/Android\ SDK
JDK=$DEV_ROOT/JDK\ 17
GRADLE=$DEV_ROOT/Gradle\ 8.11.1

for command_name in curl tar unzip sha256sum; do
    if ! command -v "$command_name" >/dev/null 2>&1; then
        echo "Не найдена команда $command_name" >&2
        exit 1
    fi
done
mkdir -p "$DOWNLOADS" "$DEV_ROOT/tmp"
export TMPDIR="$DEV_ROOT/tmp"

download() {
    local url=$1
    local output=$2
    if [[ ! -s "$output" ]]; then
        echo "Загрузка $(basename "$output")"
        curl --fail --location --retry 3 --continue-at - --output "$output.part" "$url"
        mv "$output.part" "$output"
    fi
}

if [[ ! -x "$JDK/bin/java" ]]; then
    archive=$DOWNLOADS/temurin-jdk17.tar.gz
    download \
        "https://api.adoptium.net/v3/binary/latest/17/ga/linux/x64/jdk/hotspot/normal/eclipse" \
        "$archive"
    staging=$(mktemp -d "$DEV_ROOT/jdk.XXXXXX")
    trap 'rm -rf "$staging"' EXIT
    tar -xzf "$archive" -C "$staging" --strip-components=1
    mv "$staging" "$JDK"
    trap - EXIT
fi

if [[ ! -x "$SDK/cmdline-tools/latest/bin/sdkmanager" ]]; then
    archive=$DOWNLOADS/commandlinetools-linux-15859902_latest.zip
    download \
        "https://dl.google.com/android/repository/commandlinetools-linux-15859902_latest.zip" \
        "$archive"
    echo "4e4c464f145a7512b57d088ac6c278c03c9eea610886b35a5e0804e74eedf583  $archive" \
        | sha256sum --check --status
    staging=$(mktemp -d "$DEV_ROOT/sdk.XXXXXX")
    trap 'rm -rf "$staging"' EXIT
    unzip -q "$archive" -d "$staging"
    mkdir -p "$SDK/cmdline-tools"
    mv "$staging/cmdline-tools" "$SDK/cmdline-tools/latest"
    rm -rf "$staging"
    trap - EXIT
fi

if [[ ! -x "$GRADLE/bin/gradle" ]]; then
    archive=$DOWNLOADS/gradle-8.11.1-bin.zip
    download "https://services.gradle.org/distributions/gradle-8.11.1-bin.zip" "$archive"
    echo "f397b287023acdba1e9f6fc5ea72d22dd63669d59ed4a289a29b1a76eee151c6  $archive" \
        | sha256sum --check --status
    staging=$(mktemp -d "$DEV_ROOT/gradle.XXXXXX")
    trap 'rm -rf "$staging"' EXIT
    unzip -q "$archive" -d "$staging"
    mv "$staging/gradle-8.11.1" "$GRADLE"
    rm -rf "$staging"
    trap - EXIT
fi

export JAVA_HOME=$JDK
export ANDROID_HOME=$SDK
export ANDROID_SDK_ROOT=$SDK
export PATH="$JAVA_HOME/bin:$ANDROID_HOME/cmdline-tools/latest/bin:$ANDROID_HOME/platform-tools:$PATH"

SDKMANAGER=$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager
if [[ -f "$ANDROID_HOME/platforms/android-35/android.jar" \
    && -x "$ANDROID_HOME/build-tools/35.0.0/aapt2" \
    && -x "$ANDROID_HOME/platform-tools/adb" \
    && -f "$ANDROID_HOME/licenses/android-sdk-license" ]]; then
    echo "Необходимые компоненты Android SDK уже установлены; sdkmanager не запускается."
else
    yes | "$SDKMANAGER" --sdk_root="$ANDROID_HOME" --licenses >/dev/null || true
    "$SDKMANAGER" --sdk_root="$ANDROID_HOME" \
        "platforms;android-35" \
        "build-tools;35.0.0" \
        "platform-tools"
fi

cd "$ROOT"
"$GRADLE/bin/gradle" --no-daemon clean lint assembleDebug
# The debug variant is signed by the local Android debug keystore and can be
# installed immediately. A production release needs the maintainer's own key.
OUTPUT="$ROOT/Dyak-${VERSION}-android.apk"
install -Dm644 app/build/outputs/apk/debug/app-debug.apk "$OUTPUT"
echo "Готово: $OUTPUT"
