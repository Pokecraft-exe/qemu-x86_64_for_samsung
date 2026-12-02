#!/usr/bin/env bash
#
# Build the QEMU x86_64 APK without Gradle or Android Studio, directly on the
# phone in Termux (also works on a Linux PC that has the same tools).
#
#   cd qemu-x86_64_for_samsung/android
#   bash build-apk-termux.sh            # installs missing Termux packages
#
# Steps: aapt2 (manifest + assets) -> classes.dex -> tools/apk_sign.py
# (add dex + native executables, align, APK Signature Scheme v2 via openssl).
#
# No Java is required. On some Android 15+ phones every Java program started
# from Termux (OpenJDK javac, d8, apksigner, ...) aborts inside the Android
# runtime ("Native registration unable to find class ...ProtoLogNative").
# So:
#   * if a working JDK is present, the Java sources are compiled on the phone
#     (javac + d8 from Google's r8.jar);
#   * otherwise the prebuilt prebuilt/classes.dex (built from the same
#     sources) is used.
#
# Environment overrides:
#   ANDROID_JAR      android.jar of API 34 (otherwise downloaded once)
#   AAPT2            aapt2 command
#   USE_PREBUILT_DEX=1   never try to compile the Java code
#   SIGN_KEY / SIGN_CERT  signing key + certificate (PEM). Default
#                    ~/.android/qemu-apk-key.pem / -cert.pem, created on the
#                    first run: keep them to be able to update the app.
#   ACCEPT_ANDROID_SDK_LICENSE=1   don't ask before downloading android.jar
#
# The QEMU executables are prebuilt in app/src/main/jniLibs/arm64-v8a/
# (rebuild them on a PC with build-qemu-android.sh and the Android NDK).
#
# Local experiment only: not intended for upstream QEMU submission.

set -euo pipefail

HERE=$(cd "$(dirname "$0")" && pwd)
REPO=$(cd "$HERE/.." && pwd)
OUT="$HERE/build-apk"
TOOLS="$OUT/tools"
API=34
MIN_API=29
VERSION_CODE=3
VERSION_NAME=0.3
PKG=org.qemu.x86android
ABI=arm64-v8a
APK_NAME=QEMU-x86_64.apk
MAVEN=https://dl.google.com/android/maven2
R8_VERSION=8.13.25
PREBUILT_DEX="$HERE/prebuilt/classes.dex"

info() { printf '\033[1;34m>>> %s\033[0m\n' "$*"; }
warn() { printf '\033[1;33mwarning: %s\033[0m\n' "$*" >&2; }
die() { printf '\033[1;31merror: %s\033[0m\n' "$*" >&2; exit 1; }

IS_TERMUX=0
if [ -n "${TERMUX_VERSION:-}" ] || [[ "${PREFIX:-}" == *com.termux* ]]; then
    IS_TERMUX=1
fi

# ---------------------------------------------------------------------------
# 1. Tools (all native: aapt2, python, openssl)
# ---------------------------------------------------------------------------
termux_install() {
    [ "$IS_TERMUX" = 1 ] || return 1
    info "installing Termux package $1"
    pkg install -y "$1" >/dev/null 2>&1 || apt-get install -y "$1" >/dev/null 2>&1
}

ensure_cmd() {   # ensure_cmd COMMAND PACKAGE...
    local cmd=$1; shift
    command -v "$cmd" >/dev/null 2>&1 && return 0
    for p in "$@"; do
        termux_install "$p" || true
        command -v "$cmd" >/dev/null 2>&1 && return 0
    done
    die "'$cmd' not found. On Termux: pkg install $1"
}

if [ "$IS_TERMUX" = 1 ]; then
    pkg update -y >/dev/null 2>&1 || true
fi
AAPT2=${AAPT2:-aapt2}
[ "$AAPT2" = aapt2 ] && ensure_cmd aapt2 aapt2 aapt
ensure_cmd python3 python
ensure_cmd openssl openssl-tool openssl
ensure_cmd unzip unzip
ensure_cmd curl curl
ensure_cmd sha256sum coreutils
mkdir -p "$OUT" "$TOOLS"

# ---------------------------------------------------------------------------
# 2. android.jar (framework API to link and compile against)
# ---------------------------------------------------------------------------
if [ -z "${ANDROID_JAR:-}" ]; then
    ANDROID_JAR="$OUT/android-$API.jar"
    if [ ! -f "$ANDROID_JAR" ]; then
        echo
        echo "android.jar (Android SDK Platform $API) is needed to build the APK."
        echo "It is downloaded from dl.google.com and is covered by the"
        echo "Android Software Development Kit License Agreement:"
        echo "  https://developer.android.com/studio/terms"
        if [ "${ACCEPT_ANDROID_SDK_LICENSE:-0}" != 1 ]; then
            read -r -p "Do you accept that license and want to download it? [y/N] " ans
            case "$ans" in y|Y|yes|YES) ;; *) die "android.jar is required (or set ANDROID_JAR)";; esac
        fi
        repo=https://dl.google.com/android/repository
        # Save the index first: piping curl into an awk that exits early
        # makes curl fail with "(23) Failure writing output".
        zipname=
        if curl -fsSL -o "$OUT/repository.xml" "$repo/repository2-3.xml"; then
            zipname=$(awk -v p="platforms;android-$API" \
                'index($0, "path=\"" p "\"") {f=1} f && /<url>/ {gsub(/.*<url>|<\/url>.*/, ""); print; exit}' \
                "$OUT/repository.xml" || true)
            rm -f "$OUT/repository.xml"
        fi
        zipname=${zipname:-platform-34-ext7_r03.zip}
        info "downloading $zipname"
        curl -fL --progress-bar -o "$OUT/platform.zip" "$repo/$zipname"
        unzip -p "$OUT/platform.zip" '*/android.jar' > "$ANDROID_JAR.tmp"
        mv "$ANDROID_JAR.tmp" "$ANDROID_JAR"
        rm -f "$OUT/platform.zip"
    fi
fi
[ -s "$ANDROID_JAR" ] || die "android.jar not found: $ANDROID_JAR"

# ---------------------------------------------------------------------------
# 3. Inputs: native QEMU executables + firmware
# ---------------------------------------------------------------------------
JNI="$HERE/app/src/main/jniLibs/$ABI"
for f in libqemu-system-x86_64.so libqemu-img.so; do
    [ -f "$JNI/$f" ] || die "missing $JNI/$f (build it with build-qemu-android.sh)"
done

info "staging firmware"
rm -rf "$OUT/assets" "$OUT/classes" "$OUT/dex"
mkdir -p "$OUT/assets/pc-bios" "$OUT/classes" "$OUT/dex"
for f in bios-256k.bin kvmvapic.bin linuxboot_dma.bin multiboot_dma.bin \
         vgabios.bin vgabios-stdvga.bin vgabios-cirrus.bin vgabios-virtio.bin \
         efi-e1000.rom efi-e1000e.rom efi-virtio.rom efi-rtl8139.rom; do
    if [ -f "$REPO/pc-bios/$f" ]; then
        cp "$REPO/pc-bios/$f" "$OUT/assets/pc-bios/"
    elif [ -f "$HERE/app/src/main/assets/pc-bios/$f" ]; then
        cp "$HERE/app/src/main/assets/pc-bios/$f" "$OUT/assets/pc-bios/"
    fi
done
[ -f "$OUT/assets/pc-bios/bios-256k.bin" ] || die "pc-bios/bios-256k.bin not found"
if [ -d "$REPO/pc-bios/keymaps" ]; then
    mkdir -p "$OUT/assets/pc-bios/keymaps"
    find "$REPO/pc-bios/keymaps" -maxdepth 1 -type f ! -name '*.build' ! -name '*.py' \
        -exec cp {} "$OUT/assets/pc-bios/keymaps/" \;
fi

# ---------------------------------------------------------------------------
# 4. aapt2: manifest + assets -> base APK
# ---------------------------------------------------------------------------
info "aapt2 link"
# Gradle takes the package name from build.gradle; aapt2 wants it in the manifest.
sed "s|<manifest |<manifest package=\"$PKG\" |" \
    "$HERE/app/src/main/AndroidManifest.xml" > "$OUT/AndroidManifest.xml"
rm -f "$OUT/res.zip"
"$AAPT2" compile --dir "$HERE/app/src/main/res" -o "$OUT/res.zip"
"$AAPT2" link -o "$OUT/base.apk" "$OUT/res.zip" \
    -I "$ANDROID_JAR" \
    --manifest "$OUT/AndroidManifest.xml" \
    --min-sdk-version $MIN_API --target-sdk-version $API \
    --version-code $VERSION_CODE --version-name $VERSION_NAME \
    -A "$OUT/assets" \
    -0 bin -0 rom

# ---------------------------------------------------------------------------
# 5. classes.dex: compile if Java works here, else use the prebuilt one
# ---------------------------------------------------------------------------
sources_hash() {
    (cd "$HERE" && find app/src/main/java -name '*.java' | LC_ALL=C sort | xargs cat) |
        sha256sum | cut -d' ' -f1
}

find_jdk() {
    local d
    for d in "${JAVA_HOME:-/nonexistent}" "${PREFIX:-/usr}"/lib/jvm/* /usr/lib/jvm/*; do
        [ -x "$d/bin/java" ] && { echo "${d%/}"; return 0; }
    done
    return 1
}

DEX=
if [ "${USE_PREBUILT_DEX:-0}" != 1 ] && JDK=$(find_jdk); then
    JAVA="$JDK/bin/java"
    # Start the compiler through "java -m": some javac launchers are broken.
    if ( "$JAVA" -m jdk.compiler/com.sun.tools.javac.Main -version; exit $? ) >/dev/null 2>&1; then
        info "javac ($JDK)"
        find "$HERE/app/src/main/java" -name '*.java' > "$OUT/sources.txt"
        if "$JAVA" -m jdk.compiler/com.sun.tools.javac.Main --release 8 -nowarn -encoding UTF-8 \
                -cp "$ANDROID_JAR" -d "$OUT/classes" @"$OUT/sources.txt"; then
            R8_JAR="$TOOLS/r8-$R8_VERSION.jar"
            if [ ! -s "$R8_JAR" ]; then
                info "downloading r8 (d8) $R8_VERSION"
                curl -fsSL -o "$R8_JAR.tmp" "$MAVEN/com/android/tools/r8/$R8_VERSION/r8-$R8_VERSION.jar" &&
                    mv "$R8_JAR.tmp" "$R8_JAR" || true
            fi
            info "d8"
            find "$OUT/classes" -name '*.class' > "$OUT/classes.txt"
            if [ -s "$R8_JAR" ] && "$JAVA" -Xmx1g -cp "$R8_JAR" com.android.tools.r8.D8 \
                    --release --min-api $MIN_API --lib "$ANDROID_JAR" --lib "$JDK" \
                    --output "$OUT/dex" @"$OUT/classes.txt" &&
                    [ -f "$OUT/dex/classes.dex" ]; then
                DEX="$OUT/dex/classes.dex"
            else
                warn "d8 failed"
            fi
        else
            warn "javac failed"
        fi
    else
        info "Java does not work in this Termux (Android runtime abort); skipping javac"
    fi
fi
if [ -z "$DEX" ]; then
    [ -f "$PREBUILT_DEX" ] || die "no working Java and no $PREBUILT_DEX"
    if [ -f "$PREBUILT_DEX.sources-sha256" ] &&
            [ "$(cat "$PREBUILT_DEX.sources-sha256")" != "$(sources_hash)" ]; then
        warn "prebuilt/classes.dex was built from different Java sources than the"
        warn "ones in app/src/main/java: your local code changes are NOT included."
    fi
    info "using prebuilt classes.dex"
    DEX="$PREBUILT_DEX"
fi

# ---------------------------------------------------------------------------
# 6. Package, align and sign (python + openssl)
# ---------------------------------------------------------------------------
SIGN_KEY=${SIGN_KEY:-$HOME/.android/qemu-apk-key.pem}
SIGN_CERT=${SIGN_CERT:-$HOME/.android/qemu-apk-cert.pem}
if [ ! -f "$SIGN_KEY" ] || [ ! -f "$SIGN_CERT" ]; then
    info "creating signing key $SIGN_KEY"
    python3 "$HERE/tools/apk_sign.py" keygen "$SIGN_KEY" "$SIGN_CERT"
fi

info "packaging + signing"
python3 "$HERE/tools/apk_sign.py" build "$OUT/base.apk" "$OUT/$APK_NAME" \
    "$SIGN_KEY" "$SIGN_CERT" --dex "$DEX" \
    --lib "lib/$ABI/libqemu-system-x86_64.so=$JNI/libqemu-system-x86_64.so" \
    --lib "lib/$ABI/libqemu-img.so=$JNI/libqemu-img.so"

info "built $OUT/$APK_NAME ($(du -h "$OUT/$APK_NAME" | cut -f1))"
if [ "$IS_TERMUX" = 1 ]; then
    if [ -d "$HOME/storage/downloads" ]; then
        cp "$OUT/$APK_NAME" "$HOME/storage/downloads/"
        echo "Copied to Downloads. Install it from your file manager,"
    else
        echo "Run 'termux-setup-storage' to let this script copy the APK to Downloads,"
    fi
    echo "or run: termux-open $OUT/$APK_NAME"
fi
