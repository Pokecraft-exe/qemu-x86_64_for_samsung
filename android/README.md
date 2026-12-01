# QEMU x86_64 for Android

A small Java app that runs the x86_64 system emulator (`qemu-system-x86_64`)
and `qemu-img` natively on an arm64 Android device.

> Local experiment. As required by `docs/devel/code-provenance.rst`, this
> AI-assisted code is **not** intended for upstream QEMU submission.

## How it works

* `build-qemu-android.sh` cross-compiles QEMU with the Android NDK. glib,
  pixman and libslirp are built as static libraries, so the binaries depend
  only on Android's `libc`, `libm` and `libz`.
* Android only allows apps to exec() files from their native-library
  directory, so the executables ship as `jniLibs/arm64-v8a/libqemu-system-x86_64.so`
  and `libqemu-img.so`. The app uses legacy packaging, which extracts them
  on install.
* `QemuLauncher` (Java) copies the BIOS/option ROMs from the APK assets to
  internal storage. It runs `qemu-img create -f qcow2` and starts the VM with
  `ProcessBuilder`. It also talks to the QEMU human monitor over stdin/stdout.
* `QemuService` keeps the VM alive as a foreground service.
* `MainActivity` is a basic UI for creating and choosing disks, picking an
  ISO, setting RAM and CPUs, starting and stopping the VM, and sending
  monitor commands.
* The guest display is exported over **VNC on 127.0.0.1:5900**. Use any
  Android VNC viewer on the same device to see and control it.
* Emulation uses TCG (JIT), not KVM, because the host is arm64.

## Build

```sh
# 1. Native binaries (needs NDK r26+, python3, ninja, curl, pkg-config)
ANDROID_NDK_HOME=/path/to/android-ndk-r27c android/build-qemu-android.sh

# 2. APK (needs Android SDK platform 34; open android/ in Android Studio,
#    or with Gradle 8.9+ and ANDROID_HOME set):
cd android && gradle assembleDebug
adb install app/build/outputs/apk/debug/app-debug.apk
```

## Using `QemuLauncher` from your own code

```java
QemuLauncher q = new QemuLauncher(context);
File disk = new File(q.imagesDir(), "win.qcow2");
q.createQcow2(disk, "32G");

VmConfig cfg = new VmConfig();
cfg.memoryMb = 2048;
cfg.cpus = 4;
cfg.diskPath = disk.getPath();
cfg.isoPath = "/data/user/0/org.qemu.x86android/files/iso/install.iso";
q.start(cfg, line -> Log.i("qemu", line), null);
// ...
q.sendMonitorCommand("system_powerdown");
q.stop();
```
