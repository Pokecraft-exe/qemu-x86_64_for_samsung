#!/usr/bin/env bash
#
# Build the QEMU x86_64 APK without Gradle or Android Studio, directly on the
# phone in Termux (also works on a Linux PC that has the same tools).
#
#   cd qemu-x86_64_for_samsung/android
#   bash build-apk-termux.sh            # installs missing Termux packages
#
# Steps: aapt2 (manifest + assets) -> javac -> d8 (dex) -> zip (dex + native
# executables) -> zipalign -> apksigner (debug key).
#
# Environment overrides:
#   ANDROID_JAR   path to an android.jar of API 34 (otherwise downloaded once)
#   AAPT2 D8 APKSIGNER ZIPALIGN JAVAC   tool commands
#   KEYSTORE      signing keystore (default ~/.android/debug.keystore,
#                 created on first run; keep it to be able to update the app)
#   ACCEPT_ANDROID_SDK_LICENSE=1   don't ask before downloading android.jar
#
# The QEMU executables themselves are prebuilt in
# app/src/main/jniLibs/arm64-v8a/ (rebuild them on a PC with
# build-qemu-android.sh and the Android NDK).
#
# Local experiment only: not intended for upstream QEMU submission.

set -euo pipefail

HERE=$(cd "$(dirname "$0")" && pwd)
REPO=$(cd "$HERE/.." && pwd)
OUT="$HERE/build-apk"
API=34
MIN_API=29
VERSION_CODE=2
VERSION_NAME=0.2
PKG=org.qemu.x86android
ABI=arm64-v8a
APK_NAME=QEMU-x86_64.apk

info() { printf '\033[1;34m>>> %s\033[0m\n' "$*"; }
die() { printf '\033[1;31merror: %s\033[0m\n' "$*" >&2; exit 1; }

IS_TERMUX=0
if [ -n "${TERMUX_VERSION:-}" ] || [[ "${PREFIX:-}" == *com.termux* ]]; then
    IS_TERMUX=1
fi

# ---------------------------------------------------------------------------
# 1. Tools
# ---------------------------------------------------------------------------
# command -> Termux packages that may provide it
declare -A PKGS=(
    [javac]="openjdk-17 openjdk-21"
    [aapt2]="aapt2 aapt"
    [d8]="d8"
    [apksigner]="apksigner"
    [zipalign]="zipalign aapt"
    [zip]="zip"
    [unzip]="unzip"
    [curl]="curl"
    [keytool]="openjdk-17 openjdk-21"
)

ensure_cmd() {
    local cmd=$1
    command -v "$cmd" >/dev/null 2>&1 && return 0
    if [ "$IS_TERMUX" = 1 ]; then
        for p in ${PKGS[$cmd]}; do
            info "installing Termux package $p (for $cmd)"
            pkg install -y "$p" >/dev/null 2>&1 || apt-get install -y "$p" >/dev/null 2>&1 || true
            command -v "$cmd" >/dev/null 2>&1 && return 0
        done
    fi
    die "'$cmd' not found. On Termux: pkg install ${PKGS[$cmd]%% *}"
}

JAVAC=${JAVAC:-javac}
AAPT2=${AAPT2:-aapt2}
D8=${D8:-d8}
APKSIGNER=${APKSIGNER:-apksigner}
ZIPALIGN=${ZIPALIGN:-zipalign}

if [ "$IS_TERMUX" = 1 ]; then
    pkg update -y >/dev/null 2>&1 || true
fi
[ "$JAVAC" = javac ] && ensure_cmd javac
[ "$AAPT2" = aapt2 ] && ensure_cmd aapt2
[ "$D8" = d8 ] && ensure_cmd d8
[ "$APKSIGNER" = apksigner ] && ensure_cmd apksigner
[ "$ZIPALIGN" = zipalign ] && ensure_cmd zipalign
ensure_cmd zip
ensure_cmd unzip
ensure_cmd keytool

# ---------------------------------------------------------------------------
# 2. android.jar (framework API to compile and link against)
# ---------------------------------------------------------------------------
mkdir -p "$OUT"
if [ -z "${ANDROID_JAR:-}" ]; then
    ANDROID_JAR="$OUT/android-$API.jar"
    if [ ! -f "$ANDROID_JAR" ]; then
        ensure_cmd curl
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
rm -rf "$OUT/assets" "$OUT/lib" "$OUT/classes" "$OUT/dex"
mkdir -p "$OUT/assets/pc-bios" "$OUT/lib/$ABI" "$OUT/classes" "$OUT/dex"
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
    # only the compiled keymap files, not the meson build helpers
    find "$REPO/pc-bios/keymaps" -maxdepth 1 -type f ! -name '*.build' ! -name '*.py' \
        -exec cp {} "$OUT/assets/pc-bios/keymaps/" \;
fi
cp "$JNI"/libqemu-system-x86_64.so "$JNI"/libqemu-img.so "$OUT/lib/$ABI/"

# ---------------------------------------------------------------------------
# 4. aapt2: manifest + assets -> base APK
# ---------------------------------------------------------------------------
info "aapt2 link"
# Gradle takes the package name from build.gradle; aapt2 wants it in the manifest.
sed "s|<manifest |<manifest package=\"$PKG\" |" \
    "$HERE/app/src/main/AndroidManifest.xml" > "$OUT/AndroidManifest.xml"
"$AAPT2" link -o "$OUT/base.apk" \
    -I "$ANDROID_JAR" \
    --manifest "$OUT/AndroidManifest.xml" \
    --min-sdk-version $MIN_API --target-sdk-version $API \
    --version-code $VERSION_CODE --version-name $VERSION_NAME \
    -A "$OUT/assets" \
    -0 bin -0 rom

# ---------------------------------------------------------------------------
# 5. javac + d8
# ---------------------------------------------------------------------------
info "javac"
find "$HERE/app/src/main/java" -name '*.java' > "$OUT/sources.txt"
$JAVAC --release 8 -nowarn -encoding UTF-8 \
    -cp "$ANDROID_JAR" -d "$OUT/classes" @"$OUT/sources.txt" 2>&1 |
    grep -v -e '^Note:' -e 'UnsupportedAppUsage' -e '^Picked up' || true
ls "$OUT/classes/org/qemu/x86android/MainActivity.class" >/dev/null 2>&1 || die "javac failed"

info "d8"
find "$OUT/classes" -name '*.class' > "$OUT/classes.txt"
$D8 --release --min-api $MIN_API --lib "$ANDROID_JAR" --output "$OUT/dex" @"$OUT/classes.txt"
[ -f "$OUT/dex/classes.dex" ] || die "d8 failed"

# ---------------------------------------------------------------------------
# 6. Package, align, sign
# ---------------------------------------------------------------------------
info "packaging"
cp "$OUT/base.apk" "$OUT/unsigned.apk"
(cd "$OUT/dex" && zip -q "$OUT/unsigned.apk" classes.dex)
(cd "$OUT" && zip -q -r "$OUT/unsigned.apk" "lib/$ABI")

info "zipalign"
rm -f "$OUT/aligned.apk"
"$ZIPALIGN" -f -p 4 "$OUT/unsigned.apk" "$OUT/aligned.apk"

KEYSTORE=${KEYSTORE:-$HOME/.android/debug.keystore}
if [ ! -f "$KEYSTORE" ]; then
    info "creating debug keystore $KEYSTORE"
    mkdir -p "$(dirname "$KEYSTORE")"
    keytool -genkeypair -keystore "$KEYSTORE" -storepass android -keypass android \
        -alias androiddebugkey -keyalg RSA -keysize 2048 -validity 10000 \
        -dname "CN=Android Debug,O=Android,C=US" >/dev/null 2>&1
fi

info "apksigner"
"$APKSIGNER" sign --ks "$KEYSTORE" --ks-pass pass:android --key-pass pass:android \
    --ks-key-alias androiddebugkey --out "$OUT/$APK_NAME" "$OUT/aligned.apk"
"$APKSIGNER" verify "$OUT/$APK_NAME"
rm -f "$OUT/unsigned.apk" "$OUT/aligned.apk" "$OUT/$APK_NAME.idsig"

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
