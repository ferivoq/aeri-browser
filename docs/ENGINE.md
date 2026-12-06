# Chromium engine

## Engine pin

The active revision is in [chromium.lock](../chromium.lock). Aeri 0.1.0 uses Chromium Android 159.0.8154.58.

## Initial release selection

The initial pin is Chromium Android `158.0.8127.43`, commit `bc66a537281f6ac92d4e5c46fb087b6179f7ccba`. On 23 November 2026 the Android Stable feed returned this as the latest M158 revision. It also listed `159.0.8154.18`, which Google announced as an early rollout on 18 November. Google's general M158 Android announcement named `158.0.8127.42`. The successor tag and local checkout resolve to the same commit as the feed. [Android Stable feed](https://chromiumdash.appspot.com/fetch_releases?channel=Stable&platform=Android&num=8) · [M158 release](https://chromereleases.googleblog.com/2026/11/chrome-for-android-update_0281314271.html) · [M159 early rollout](https://chromereleases.googleblog.com/2026/11/chrome-for-android-update_0145322301.html) · [Chromium tag](https://chromium.googlesource.com/chromium/src/+/refs/tags/158.0.8127.43)

Build the upstream public application with GN and `autoninja`. `chrome_public_apk` specifies the APK name `ChromePublic` and packages Chromium's Android browser application. The selected DEPS pins Android NDK `30.0.16248370`, build tools `37.0.0`, the `android-37.2` SDK package, and Chromium's JDK 25 build. [Android BUILD.gn](https://chromium.googlesource.com/chromium/src/+/bc66a537281f6ac92d4e5c46fb087b6179f7ccba/chrome/android/BUILD.gn) · [Pinned DEPS](https://chromium.googlesource.com/chromium/src/+/bc66a537281f6ac92d4e5c46fb087b6179f7ccba/DEPS)

## Kotlin and Compose

M158's Android GN library rule compiles Kotlin and supports `enable_compose = true`. The rule passes the pinned Compose compiler plugin to `compile_kt.py`. The AndroidX GN definitions include Compose UI, Foundation, and Material 3. Chromium's Bricks target uses Compose and hosts a `ComposeView` in an Android coordinator. GN rejected Aeri's Kotlin files until its source directory was added to the pinned allowlist. Aeri still needs an in-app smoke test for its Compose lifecycle and insets. [GN Kotlin rule](https://chromium.googlesource.com/chromium/src/+/bc66a537281f6ac92d4e5c46fb087b6179f7ccba/build/config/android/internal_rules.gni) · [AndroidX targets](https://chromium.googlesource.com/chromium/src/+/bc66a537281f6ac92d4e5c46fb087b6179f7ccba/third_party/androidx/BUILD.gn) · [Bricks GN target](https://chromium.googlesource.com/chromium/src/+/bc66a537281f6ac92d4e5c46fb087b6179f7ccba/chrome/browser/ui/android/bricks/internal/BUILD.gn)

Keep Chromium's native rendering view and browser-control container. If Aeri encounters a Compose packaging or lifecycle issue, begin with Android Views and swap the control content for a `ComposeView` when the issue is resolved. Keep the controller contract, height reporting, and compositor container during the swap.

## Identity and upstream services

The baseline uses the Chromium development identity `org.chromium.chrome`. The `chrome_public_manifest_package` GN argument can set the Aeri APK's application ID. Aeri uses `org.aeribrowser` for signed public releases and `org.aeribrowser.dev` for development. Review provider authorities and external intents in the merged manifest, verify the signer and ID on the APK, and carry upstream and bundled dependency notices forward. Use separate distribution signing credentials stored outside Git. [Public APK template](https://chromium.googlesource.com/chromium/src/+/bc66a537281f6ac92d4e5c46fb087b6179f7ccba/chrome/android/chrome_public_apk_tmpl.gni)

Preserve the upstream sandbox, site isolation, certificate verification, profile separation, and download protections. Begin with the public build's service configuration. Chromium documents that some Google services need API credentials. [Android build guide](https://chromium.googlesource.com/chromium/src/+/bc66a537281f6ac92d4e5c46fb087b6179f7ccba/docs/android_build_instructions.md)

## Aeri privacy configuration

The Aeri Android package denies usage and crash upload consent in the Java and native services. It also skips crash upload jobs, Android UMA atom forwarding, Domain Reliability, and certificate report uploads. The build uses Chromium’s unbranded configuration and excludes official Google API keys. The configured search engine, filter-list downloads, and security updates can still make the network requests needed for those features. Certificate verification and site isolation keep their upstream behavior.

Aeri stores presentation and filtering overrides per origin. Private overrides are held in memory and cleared when the private profile closes. Chromium’s content settings own website permissions and cookie policies. Network filters use separate ad, tracker, cookie-notice, and harmful-site lists. The cookie-notice appearance control accepts ordinary hide selectors. It never clicks a consent button.

Translate opens Google’s website translator, which serves the translated page from `translate.goog`. Aeri asks before sending the page address and offers to remember that choice. It uses the device language as the initial target, and Back returns to the original page.
