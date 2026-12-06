# Aeri Browser

Aeri is an Android browser built on Chromium, with a bottom address bar, tab previews, bookmark spaces, Read Later, reader mode, and optional AI. This repository contains the browser changes and the Astro website.

[Screenshots and features](https://ferivoq.github.io/aeri-browser/) · [Release notes](https://ferivoq.github.io/aeri-browser/releases.html)

## Install

The [Releases page](https://github.com/ferivoq/aeri-browser/releases) lists signed ARM64 APKs, versions and release notes. The public package is `org.aeribrowser`. Development builds use `org.aeribrowser.dev` and install alongside it.

## Build and contribute

The engine and build tools are pinned in [chromium.lock](chromium.lock). [Build instructions](docs/BUILDING.md) cover checkout, application builds and tests. Aeri's Android code is in `product/` and the ordered Chromium patches are in `patches/`. See [Updating Chromium](docs/UPDATING_CHROMIUM.md) for engine rolls.

For the [website](website/README.md), run `npm ci` and `npm run dev` in `website/`. A production build emits static pages. Website downloads point to the exact APK attached to the latest stable GitHub Release.

## Releases

Follow [the release checklist](docs/RELEASING.md) to sign, verify and test an APK, then publish its release notes. Website deployment is enabled only for the public repository.

Aeri source is licensed under the [BSD 3-Clause License](LICENSE). Chromium and bundled dependencies retain their respective licenses.
