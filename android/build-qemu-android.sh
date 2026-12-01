#!/usr/bin/env bash
#
# Cross-compile qemu-system-x86_64 and qemu-img for Android (arm64-v8a)
# using the Android NDK, and drop them into the Android app's jniLibs so
# that the Java wrapper can execute them.
#
# Usage:
#   ANDROID_NDK_HOME=/path/to/android-ndk-r27c android/build-qemu-android.sh
#
# Optional environment:
#   ANDROID_API   minimum API level (default 29)
#   ANDROID_ABI   arm64-v8a (default) or x86_64
#   JOBS          parallel build jobs (default: nproc)
#   WORK_DIR      scratch dir for dependency sources/builds
#                 (default: <repo>/build-android)
#
# Dependencies (glib, pixman) are fetched as source tarballs and built as
# static libraries, so the resulting executables only link dynamically
# against Android system libraries (libc, libm, libdl, libz, liblog).
#
# Local experiment only: per docs/devel/code-provenance.rst this is not
# intended for upstream submission.

set -euo pipefail

SRC_DIR=$(cd "$(dirname "$0")/.." && pwd)
NDK=${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-}}
API=${ANDROID_API:-29}
ABI=${ANDROID_ABI:-arm64-v8a}
JOBS=${JOBS:-$(nproc)}
WORK_DIR=${WORK_DIR:-$SRC_DIR/build-android}

GLIB_VER=2.80.5
PIXMAN_VER=0.42.2
SLIRP_VER=4.8.0

if [ -z "$NDK" ] || [ ! -d "$NDK/toolchains/llvm/prebuilt" ]; then
    echo "error: set ANDROID_NDK_HOME to an Android NDK (r26 or newer)" >&2
    exit 1
fi

case "$ABI" in
    arm64-v8a) TRIPLE=aarch64-linux-android; CPU_FAMILY=aarch64; CPU=armv8-a ;;
    x86_64)    TRIPLE=x86_64-linux-android;  CPU_FAMILY=x86_64;  CPU=x86_64 ;;
    *) echo "error: unsupported ABI $ABI" >&2; exit 1 ;;
esac

TC=$(echo "$NDK"/toolchains/llvm/prebuilt/*)
CC="$TC/bin/${TRIPLE}${API}-clang"
CXX="$TC/bin/${TRIPLE}${API}-clang++"
PREFIX="$WORK_DIR/sysroot-$ABI"
OUT_DIR="$SRC_DIR/android/app/src/main/jniLibs/$ABI"
ASSET_DIR="$SRC_DIR/android/app/src/main/assets/pc-bios"

mkdir -p "$WORK_DIR/src" "$PREFIX" "$OUT_DIR" "$ASSET_DIR"

# Use the meson wheel bundled with QEMU for building the dependencies.
if [ ! -x "$WORK_DIR/venv/bin/meson" ]; then
    python3 -m venv "$WORK_DIR/venv"
    "$WORK_DIR/venv/bin/pip" install -q --no-index "$SRC_DIR"/python/wheels/meson-*.whl
    # glib's build scripts need 'packaging'
    "$WORK_DIR/venv/bin/pip" install -q packaging
fi
export PATH="$WORK_DIR/venv/bin:$PATH"

# ---------------------------------------------------------------------------
# Meson cross file used for the dependencies
# ---------------------------------------------------------------------------
CROSS_FILE="$WORK_DIR/android-$ABI.cross"
cat > "$CROSS_FILE" <<EOF
[binaries]
c = '$CC'
cpp = '$CXX'
ar = '$TC/bin/llvm-ar'
strip = '$TC/bin/llvm-strip'
ranlib = '$TC/bin/llvm-ranlib'
pkg-config = 'pkg-config'

[properties]
pkg_config_libdir = '$PREFIX/lib/pkgconfig'

[built-in options]
c_args = ['-fPIC']
cpp_args = ['-fPIC']
default_library = 'static'
prefix = '$PREFIX'
libdir = 'lib'

[host_machine]
system = 'android'
cpu_family = '$CPU_FAMILY'
cpu = '$CPU'
endian = 'little'
EOF

fetch() {
    local url=$1 dir=$2
    if [ ! -d "$WORK_DIR/src/$dir" ]; then
        echo ">>> fetching $url"
        curl -fsSL "$url" | tar -xJ -C "$WORK_DIR/src" 2>/dev/null ||
            curl -fsSL "$url" | tar -xz -C "$WORK_DIR/src"
    fi
}

meson_dep() {
    local dir=$1; shift
    local bdir="$WORK_DIR/build-$dir-$ABI"
    if [ ! -f "$bdir/.installed" ]; then
        rm -rf "$bdir"
        meson setup "$bdir" "$WORK_DIR/src/$dir" --cross-file "$CROSS_FILE" \
            --buildtype=release "$@"
        ninja -C "$bdir" -j "$JOBS"
        ninja -C "$bdir" install
        touch "$bdir/.installed"
    fi
}

# ---------------------------------------------------------------------------
# glib (pulls pcre2, libffi and proxy-libintl in as meson subprojects)
# ---------------------------------------------------------------------------
fetch "https://download.gnome.org/sources/glib/${GLIB_VER%.*}/glib-$GLIB_VER.tar.xz" \
      "glib-$GLIB_VER"
meson_dep "glib-$GLIB_VER" \
    --force-fallback-for=libffi,pcre2,proxy-libintl \
    -Dtests=false -Dintrospection=disabled -Dnls=disabled -Dselinux=disabled \
    -Dxattr=false -Dlibmount=disabled -Dman-pages=disabled \
    -Ddocumentation=false -Dsysprof=disabled -Dlibelf=disabled

# ---------------------------------------------------------------------------
# pixman
# ---------------------------------------------------------------------------
fetch "https://www.cairographics.org/releases/pixman-$PIXMAN_VER.tar.gz" \
      "pixman-$PIXMAN_VER"
meson_dep "pixman-$PIXMAN_VER" \
    -Dtests=disabled -Dopenmp=disabled -Dgtk=disabled -Dlibpng=disabled \
    -Da64-neon=disabled -Darm-simd=disabled -Dneon=disabled

# ---------------------------------------------------------------------------
# libslirp (user-mode networking; static so no libslirp.so.0 is needed)
# ---------------------------------------------------------------------------
fetch "https://gitlab.freedesktop.org/slirp/libslirp/-/archive/v$SLIRP_VER/libslirp-v$SLIRP_VER.tar.gz" \
      "libslirp-v$SLIRP_VER"
meson_dep "libslirp-v$SLIRP_VER"

# ---------------------------------------------------------------------------
# QEMU
# ---------------------------------------------------------------------------
# The deps are static, so pkg-config must always report their private
# dependencies (pcre2, ffi, intl, ...).
PKG_WRAPPER="$WORK_DIR/pkg-config-android"
cat > "$PKG_WRAPPER" <<EOF
#!/bin/sh
export PKG_CONFIG_LIBDIR='$PREFIX/lib/pkgconfig'
export PKG_CONFIG_SYSROOT_DIR=
exec pkg-config --static "\$@"
EOF
chmod +x "$PKG_WRAPPER"

QBUILD="$WORK_DIR/qemu-$ABI"
mkdir -p "$QBUILD"
(
    cd "$QBUILD"
    PKG_CONFIG="$PKG_WRAPPER" \
    CC="$CC" CXX="$CXX" \
    AR="$TC/bin/llvm-ar" NM="$TC/bin/llvm-nm" RANLIB="$TC/bin/llvm-ranlib" \
    STRIP="$TC/bin/llvm-strip" OBJCOPY="$TC/bin/llvm-objcopy" \
    READELF="$TC/bin/llvm-readelf" \
    "$SRC_DIR/configure" \
        --cross-prefix="$TRIPLE-" \
        --host-cc=cc \
        --target-list=x86_64-softmmu \
        --without-default-features \
        --enable-tcg \
        --enable-tools \
        --enable-pixman \
        --enable-hmp \
        --enable-vdi --enable-vmdk --enable-vhdx --enable-vpc --enable-qed \
        --enable-qcow1 --enable-parallels --enable-dmg --enable-bochs \
        --enable-cloop --enable-vvfat \
        --enable-vnc \
        --enable-slirp \
        --enable-fdt=internal \
        --disable-user \
        --disable-docs \
        --disable-guest-agent \
        --disable-werror \
        --disable-pie \
        --extra-cflags="-fPIE" \
        --extra-ldflags="-pie -llog -Wl,-z,max-page-size=16384"
    ninja -j "$JOBS" qemu-system-x86_64 qemu-img
)

# Android only packages/extracts files named lib*.so from jniLibs, and only
# the app's native library dir is allowed to hold executables on API 29+.
# Ship the executables under lib*.so names; the Java wrapper execs them.
"$TC/bin/llvm-strip" -o "$OUT_DIR/libqemu-system-x86_64.so" "$QBUILD/qemu-system-x86_64"
"$TC/bin/llvm-strip" -o "$OUT_DIR/libqemu-img.so" "$QBUILD/qemu-img"

# Firmware needed by the default "pc"/"q35" machines.
for f in bios-256k.bin kvmvapic.bin linuxboot_dma.bin multiboot_dma.bin \
         vgabios.bin vgabios-stdvga.bin vgabios-cirrus.bin vgabios-virtio.bin \
         efi-e1000.rom efi-e1000e.rom efi-virtio.rom efi-rtl8139.rom; do
    [ -f "$SRC_DIR/pc-bios/$f" ] && cp "$SRC_DIR/pc-bios/$f" "$ASSET_DIR/"
done
cp -r "$SRC_DIR/pc-bios/keymaps" "$ASSET_DIR/" 2>/dev/null || true

echo ">>> done:"
ls -la "$OUT_DIR"
