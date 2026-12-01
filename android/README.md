# QEMU x86_64 for Android

A native Android app that runs an x86_64 virtual machine on an arm64 phone
(for example a Samsung Galaxy), using QEMU compiled for Android.

> Local experiment. As required by `docs/devel/code-provenance.rst`, this
> AI-assisted code is **not** intended for upstream QEMU submission.

## Build the APK on the phone (Termux)

```sh
pkg install git
git clone -b <branch> https://github.com/<you>/qemu-x86_64_for_samsung
cd qemu-x86_64_for_samsung/android
bash build-apk-termux.sh
```

The script:

1. installs any missing Termux packages (`aapt2`, `python`, `openssl-tool`,
   `unzip`, `curl`);
2. downloads `android.jar` (SDK Platform 34) once, after asking you to accept
   the Android SDK license (or pass your own copy with `ANDROID_JAR=...`);
3. links the manifest and firmware with `aapt2`;
4. gets the app code (`classes.dex`): if Java works in your Termux it
   compiles `app/src/main/java` (OpenJDK + Google's d8). On many Android 15+
   phones every Java program in Termux aborts with *"Native registration
   unable to find class ...ProtoLogNative"*, so it otherwise uses the
   committed `prebuilt/classes.dex`, built from the same sources;
5. adds the code and the QEMU executables, aligns and signs the APK
   (APK Signature Scheme v2) with `tools/apk_sign.py`, which uses only Python
   and openssl. The key is `~/.android/qemu-apk-key.pem` (created on the
   first run; keep it so later builds install as updates);
6. writes `android/build-apk/QEMU-x86_64.apk` and copies it to Downloads if
   you ran `termux-setup-storage`. Install it from your file manager
   (allow "install unknown apps" for it).

No Gradle, Android Studio or NDK is needed. The QEMU executables are already
built and committed in `app/src/main/jniLibs/arm64-v8a/`.

### Rebuilding the QEMU executables (PC with the Android NDK)

```sh
ANDROID_NDK_HOME=/path/to/android-ndk-r27c android/build-qemu-android.sh
```

This cross-compiles `qemu-system-x86_64` and `qemu-img`. glib, pixman and
libslirp are linked in statically, so the binaries only need Android's
`libc`, `libm` and `libz`. They are 16 KB page aligned (Android 15+).
Commit the updated `jniLibs`, then run `build-apk-termux.sh` again.
Android Studio / Gradle (`android/` project) works too.

## Using the app

* **First start:** the app asks for boot media. You can pick an existing
  **qcow2** disk, create a new one, choose an **ISO**, or use both. Then tap
  **Start VM**.
* **Screen:** the VM screen is drawn natively in the app. QEMU's display
  goes to the app over a private unix socket; no VNC app or network port is
  involved.
* **Screen size and rotation:** the guest gets the phone's screen size
  (times the *Resolution* setting, 50% by default) when it boots. When you
  rotate the phone, or the window is resized (split screen or Samsung DeX),
  the new size is sent to the guest at once. With the default **virtio-vga**
  adapter, a guest with a virtio-gpu driver switches to the new resolution:
  Linux desktops (GNOME, KDE, ...) do this out of the box, and Windows needs
  the virtio-win display driver. Firmware, bootloaders and guests without
  that driver keep their own mode, and the picture is fitted to the screen.
* **☰ burger menu** (top left, or the Back button):
  * VM: start, pause/resume, ACPI power button, reset, force stop
  * Boot media: hard disk (qcow2), CD/DVD (ISO, can be swapped while the VM
    runs), boot order
  * Keyboard & mouse: show the keyboard, Ctrl+Alt+Del, Esc, Tab, Windows key,
    Alt+Tab, Alt+F4, F1–F12
  * Display: resolution scale, "fit VM to screen now", display adapter
  * Settings: memory, CPUs, machine (q35/pc), disk interface (IDE/SATA or
    VirtIO), network, extra QEMU arguments
  * Tools: qemu-img create / info / check / resize / convert-to-qcow2, QEMU
    monitor & log console, file-access permission
* **Touch:** tap = left click, long press = right click, drag = drag,
  two-finger drag = scroll wheel. USB/Bluetooth mice and keyboards (and DeX)
  are passed through.
* **Files:** to use disks and ISOs where they are (e.g. in Download), allow
  *All files access* when asked. Otherwise the app can copy them into its own
  storage. New disks are created in `/storage/emulated/0/QEMU/`, or in the
  app's folder without that permission.
* The VM runs in a foreground service (with a notification), so it keeps
  running while you use other apps.

## Code map

| File | Purpose |
|---|---|
| `MainActivity.java` | full-screen display, burger drawer, dialogs, tools |
| `DisplayView.java` | native rendering, touch/mouse/keyboard, size & rotation → guest |
| `RfbClient.java` | minimal RFB client (raw, copyrect, ExtendedDesktopSize) |
| `QemuService.java` | foreground service owning the QEMU process |
| `QemuLauncher.java` | runs `qemu-system-x86_64` / `qemu-img`, monitor commands |
| `VmConfig.java` | VM settings → QEMU command line |
| `StoragePaths.java`, `VmPrefs.java`, `KeyMap.java` | file access, settings, key codes |

Emulation uses TCG (software JIT): there is no KVM for x86 guests on an ARM
phone, so expect it to be much slower than a PC. Lightweight guests
(Alpine, Debian with a light desktop, older Windows) work best.
