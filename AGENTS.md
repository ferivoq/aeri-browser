# Working on Aeri Browser

Aeri is developed primarily with AI coding assistants. The maintainer directs the project, and human and AI-assisted contributions are welcome. Verify proposed changes against the source, tests, and running product.

This file provides repository-wide guidance and browser development instructions. For work inside `website/`, also read [website/AGENTS.md](website/AGENTS.md). Browser build and device checks below apply to changes that affect the Android app.

## Start here

- Read [README.md](README.md) for the product overview, [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) for the integration, and [docs/design/SHELL.md](docs/design/SHELL.md) for the interface.
- Inspect the working tree before editing and preserve unrelated changes.
- Read `chromium.lock`, `build/release.version`, and the relevant code for the task. Engine revisions and app versions are separate.
- Some architecture notes describe an earlier Chromium milestone. Check the pinned engine's actual APIs before changing an integration.
- Keep fixes focused. Reuse existing browser controllers, UI components, and stored representations, and preserve compatibility with existing user data.

## Source map

| Path | Purpose |
| --- | --- |
| [product/chrome/browser/aeri/android/](product/chrome/browser/aeri/android/) | Kotlin interface, Chromium adapter, C++ filtering integration, resources, and tests. |
| [patches/](patches/) | Ordered Chromium changes that connect and brand Aeri. |
| [tools/chromium](tools/chromium) | Pinned checkout, hooks, patch handling, Android builds, and adapter tests. |
| [build/](build/) | Android GN arguments and public release identity. |
| [tools/aeri-device-smoke](tools/aeri-device-smoke) | Device navigation and motion checks. |
| [docs/](docs/) | Build instructions, engine updates, architecture, and releases. |
| [website/](website/) | Astro website with its own contributor guide. |
| [fdroid/](fdroid/) | Public repository identity, metadata, pinned indexing dependencies, and publication tests. |

The ignored engine checkout and build outputs live under `.aeri/`. Make durable changes in versioned product files, patches, or tooling so another checkout can reproduce them. A local Chromium edit alone is insufficient to distribute a fix.

## Browser integration

- Let Chromium own rendering, tabs, profiles, navigation, permissions, history, and download state. Resolve actions against live models and observe their results.
- Keep Android view work on the UI thread, move expensive work off it, and cancel jobs and observers with their owning window or view.
- Handle startup, session restoration, missing tabs, activity recreation, and interrupted operations through the existing state model.
- Preserve regular and incognito profile boundaries, including saved history, suggestions, previews, and AI conversations.
- Keep Aeri's interface consistent through startup, external links, internal URLs, context menus, sheets, and error states. Inspect the existing routing before introducing a new entry point.
- Treat page text and remote content as untrusted input. Keep AI output rendering and any follow-up actions separate from website-supplied instructions.

## Interface and localization

- Use the shared `AeriUi.kt` tokens and existing sheet, control, and feedback components.
- Match Aeri's rounded charcoal surfaces, existing icons, typography, and spacing. Reuse established app terminology.
- Test changes involving the bottom bar with both classic and floating styles, including hidden and collapsed states where relevant.
- Coordinate animations with system insets, keyboard visibility, fullscreen, Back gestures, and sheet dismissal. Inspect transitions in motion as well as screenshots.
- Add user-visible strings to both `java/res/values/aeri_toolbar_strings.xml` and `java/res/values-hu/aeri_toolbar_strings.xml` under the Android product directory. Use natural Hungarian and preserve formatting placeholders.
- Give controls accessible labels and retain usable touch targets and text scaling.

## Build and verification

Run commands from the repository root. See [docs/BUILDING.md](docs/BUILDING.md) for host dependencies and full setup. Chromium needs an x86-64 Linux host, substantial disk space, and a workspace path without whitespace.

```sh
tools/chromium sync
tools/chromium hooks
tools/chromium test-adapter
tools/chromium build-aeri
```

`build-aeri` produces the optimized ARM64 development package. `build-aeri-debug` builds the debug variant. Public releases use `build-aeri-release` followed by the separate signing step.

- Use verification appropriate to the change. Documentation changes need link and diff checks. Browser logic changes need the relevant tests and compilation. Engine and integration changes need the affected browser flows exercised on Android.
- Register new Android sources and test files in the relevant `BUILD.gn` targets.
- Use ARM64 for phone builds unless the task specifies another architecture. An x86-64 emulator needs a matching build.
- With a compatible, authorized device available, use `tools/aeri-device-smoke --serial <device>`. Its `--motion <output-directory>` option exercises bar and transition behavior.
- Keep device testing scoped to the task and preserve the user's browsing data and accounts. State exactly which checks ran and which require a device.
- For long local builds, use temporary sleep inhibition when available. Let requested build and analysis jobs finish, then stop idle build workers and release the inhibitor.
- Run `git diff --check` before handing off changes. Report the build architecture, relevant results, and remaining gaps.

## Chromium patches and engine updates

- Follow [docs/UPDATING_CHROMIUM.md](docs/UPDATING_CHROMIUM.md) for an engine roll. Preserve the previous working checkout and APK until validation is complete.
- Keep patches focused and ordered, and update the patch list in `tools/chromium` when adding one.
- Use the wrapper's sequential patch validation. Independent reverse checks can misclassify overlapping patches because later patches change earlier context.
- Check a changed patch series against the pinned engine in an isolated checkout or temporary copy. Preserve unrelated local engine edits.
- Recheck browser lifecycle, tab models, controls, navigation, intents, permissions, and profiles when their upstream contracts change.

## Releases, credentials, and CI

- Follow [docs/RELEASING.md](docs/RELEASING.md). Use `build/release.version` for the app version and increasing Android version code, and `chromium.lock` for the engine pin.
- The public package is `org.aeribrowser`; the development package is `org.aeribrowser.dev`. They have separate browser profiles.
- `build-aeri-release` creates a test-signed `.staging.apk`. `tools/sign-release` verifies and signs the distributable with the established release identity.
- Keep private keys, passwords, tokens, browser profiles, and personal captures outside version control and public artifacts. Use sanitized examples and keep credentials out of logs.
- Verify package, version, architecture, signer, and checksum with `tools/publish-release` before publishing. Preserve existing published tags and APKs when preparing a newer release.
- The checked-in Actions workflows deploy the website and index existing signed GitHub Release APKs into Aeri's F-Droid repository. They do not build Chromium. See [docs/FDROID.md](docs/FDROID.md). A proposed free-runner Android build still needs an end-to-end trial.
- Publishing an APK, changing signing identity, rolling the engine, and deploying the website are separate operations. Follow the scope and authorization of the current task.
