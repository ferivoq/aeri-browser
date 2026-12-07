# Building Aeri for Android

Use an x86-64 Linux host with Git, Bash, Python 3, Bubblewrap, flock, and a Chromium-compatible build environment. The Android checkout and its build outputs need hundreds of gigabytes of free disk space. Keep the workspace path free of whitespace. [Chromium Android build requirements](https://chromium.googlesource.com/chromium/src/+/dddaafb376caed960222ec039fe068737c3bb2db/docs/android_build_instructions.md)

## Baseline

Run from the Aeri workspace. The sync and hooks stages need HTTPS access to upstream Git, CIPD, and Google Cloud Storage.

```bash
tools/chromium sync
tools/chromium hooks
tools/chromium build
```

The wrapper verifies both Git pins, sets gclient's Android configuration, and preserves the checkout between retries. Bubblewrap mounts other filesystems read-only for Chromium tools and remaps `/tmp` to the workspace. Keep `.aeri/` within the workspace so the checkout, SDK, NDK, build and package caches, and artifacts stay on the same disk. The wrapper also requires `flock`.

The build invokes GN with [the ARM64 development arguments](../build/android-arm64.gn) and runs `autoninja -C out/AndroidArm64 chrome_public_apk`. Reduced native symbols save link time and disk space. Siso writes `.aeri/upstream/src/out/AndroidArm64/apks/ChromePublic.apk`. On success the wrapper also saves a versioned baseline APK to `.aeri/apks/`.

Keep `proprietary_codecs = true` and `ffmpeg_branding = "Chrome"` in the shared Android arguments. They enable common MP4/H.264/AAC media and Chromium's HLS demuxer. The FFmpeg setting chooses its codec configuration; Aeri remains unbranded with `is_chrome_branded = false`. Validate both media elements and Media Source Extensions on a native ARM64 device when changing these settings.

Set `AERI_BUILD_JOBS=8` to limit parallel build jobs, and `NINJA_BUILD_IN_BACKGROUND=1` to lower compilation priority while using the PC. These controls apply to Aeri builds and the adapter suite.

## Aeri adapter

```bash
tools/chromium test-adapter
tools/chromium build-aeri
tools/chromium build-aeri-debug
```

The adapter suite compiles against the pinned Chromium GN targets in `out/AeriAdapter`. It uses a temporary mount of the Aeri Kotlin allowlist to keep tracked Chromium files untouched during the tests. `build-aeri` applies the patch series and builds the optimized ARM64 APK in `out/AeriArm64` for use and performance testing on a phone. It saves the APK as `.aeri/apks/Aeri-<version>-arm64.apk`. `build-aeri-debug` reuses `out/AndroidArm64` for development with Chromium's debug checks and saves a separate `Aeri-debug` APK. Both builds use the `org.aeribrowser.dev` package, Aeri branding, and debug signing.

The Aeri shell shares Chromium's scrolling bottom bar slot and viewport sizing. Set `--disable-aeri-toolbar` in the debug browser's command line to restore Chromium's toolbar configuration.

For repeat builds, patch detection unwinds a temporary copy in reverse order. It validates missing patches in order before changing the checkout, so overlapping patches are recognized and a conflicting local edit stops the operation before pending patches are applied.

## Device validation

Use an authorized Android 10 or later device with `arm64-v8a` in its ABI list. Check the list with `adb shell getprop ro.product.cpu.abilist`. Verify the APK ID and signer before installing. The baseline installed on the Android 15 emulator and crashed during startup in its ARM64 translation layer. The connected native ARM64 phone successfully launched the baseline's Chromium tabbed activity. Use the phone for the toolbar smoke test. [Upstream device instructions](https://chromium.googlesource.com/chromium/src/+/dddaafb376caed960222ec039fe068737c3bb2db/docs/android_build_instructions.md)

Once built and installed, confirm first run, HTTPS page load, the omnibox, back and forward, new tabs, tab switching, and loading after a process restart. Use the same device to compare the Aeri adapter. The product build and device validation use ARM64.

With the APK installed and Aeri in the foreground, run the [device smoke test](../tools/aeri-device-smoke). It opens weeb.hu and creates a temporary loopback fixture through ADB reverse to exercise real navigation, history, reload, and viewport scrolling. The screenshot option writes to the workspace.

Pass `--serial` to use a wireless ADB endpoint or emulator serial. Install a native x86_64 build for an x86_64 emulator. The motion checks use a local article, record both bar styles, and inspect playback frames for a cached bar underneath the live slide. They also check a canceled edge Back gesture when gesture navigation is enabled. Enable Page summaries in Aeri and install FFmpeg and ffprobe before running the motion checks.

```sh
tools/aeri-device-smoke --serial emulator-5566 --fixture-host 10.0.2.2 --motion .aeri/motion-check
```

```bash
tools/aeri-device-smoke --screenshots .aeri/screenshots/device-smoke
```

Check Empty and Tabs on the OnePlus as well. Open a separate Aeri window for Empty and use two real pages to verify the carousel. Check a search-engine results page and confirm the active page survives backgrounding, rotation, and activity recreation.


## Signed Android release

The public application ID is `org.aeribrowser`. Its independent version and increasing Android version code are defined in [release.version](../build/release.version). The version of the browser engine comes from [chromium.lock](../chromium.lock). Android can install the public and development packages together, each with a separate browser profile. The development package appears as **Aeri Dev** with a DEV badge on its launcher icon.

```bash
tools/chromium build-aeri-release
tools/sign-release
```

The first command produces a Chromium test-signed input with the filename suffix `.staging.apk`. The second verifies the package ID, app version, ABI, alignment, and private key identity and writes the distributable `.aeri/apks/Aeri-<version>-arm64.apk`. The signer checks the certificate SHA-256 against the fingerprint in `build/release.version` before signing and again before moving the verified APK into place.

For native x86-64 Android devices and emulators, use the same release version and signing identity.

```bash
AERI_ANDROID_ABI=x86_64 tools/chromium build-aeri-release
AERI_ANDROID_ABI=x86_64 tools/sign-release
```

The x86-64 build uses `out/AeriEmulator` and produces `.aeri/apks/Aeri-<version>-x86_64.apk`. Use `AERI_ANDROID_ABI=x86_64 tools/chromium build-aeri` for the development package.

The public build generates the full Chromium third-party notices, including Aeri’s BSD license. Open **Settings → About → Open-source licenses** to read the copy included in the APK.

For the official signing identity, keep the encrypted `aeri-release.p12` (alias `aeri-release`) and its separate, private `keystore.pass` outside the source checkout. By default the signer finds both under `${XDG_DATA_HOME:-$HOME/.local/share}/aeri-signing`; `AERI_SIGNING_DIR` can select another private directory. Use mode 0700 on the directory and 0600 for each file. Back up the key and password securely so future versions can update the same installation. A fork distributing its own builds should use its own signing identity, fingerprint and application ID.
