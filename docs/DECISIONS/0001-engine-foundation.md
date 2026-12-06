# 0001 · Chromium Android as the engine foundation

Accepted for the initial implementation.

Build upstream Chromium's public Android application at an official Android Stable revision. Keep the pin and the product patch series in the Aeri workspace and keep the gclient tree in the local build workspace. GN consumes the product library at build time. An activity-scoped coordinator connects it to the existing Android lifecycle.

This gives Aeri Chromium's tab and profile model, native compositor, browser controls, and navigation stack within one APK. Each engine update has an explicit upstream commit and a reviewable product diff. Kotlin and Compose can use Chromium's build rules while native Android views own content and browser-control geometry.

The first build milestone is the pristine `chrome_public_apk`. The following adapter milestone preserves Chromium tab selection and restoration while translating the active tab into a product presentation state. Branding uses the public APK package override, original icons and strings, and separate signing. [Engine verification](../ENGINE.md) · [Architecture](../ARCHITECTURE.md) · [Build procedure](../BUILDING.md)
