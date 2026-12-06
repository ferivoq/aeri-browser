# Aeri F-Droid repository

The official Aeri binary repository is published with the website at:

**https://aeri.ferencmeszaros.hu/fdroid/repo**

Its permanent repository certificate fingerprint is:

```text
E1D076C14CFE95DCA1ABBDBE809F16C0AEB17C6912B23B446A7891AFDA5AC4CD
```

Use the website’s F-Droid button or scan its installation QR code to add the fingerprint-pinned repository. Users receive stable Aeri updates through their F-Droid client. This is Aeri’s own repository, separate from the main f-droid.org catalogue.

## Automated releases

Publishing or editing a GitHub Release refreshes the website workflow on `main`. The same job builds the Astro website and its F-Droid feed, then publishes them as one Pages artifact. Website-only deployments also regenerate the feed. A failed verification or signing step leaves the previous deployment intact.

The job consumes the same `website/dist/release.json` as the website download. `tools/update-fdroid` downloads that stable ARM64 asset, checks its size and SHA-256, and uses the shared `tools/aeri_release.py` verifier to check the Android package, version, architecture, release certificate, and non-debuggable identity. It reads the version code from `build/release.version` at the release tag so a version prepared on `main` does not change the current stable feed.

The existing live signed index is verified before checking for an Android version-code rollback. Drafts, prereleases, mismatched APKs, a different APK signer or repository key, and a combined site larger than 900 MB stop publication. APKs keep their original Android release signature. Index generation does not build Chromium or require the Android APK signing key.

Repository metadata lives in `fdroid/metadata.yml`; the public identity and certificate live in `fdroid/repository.json` and `fdroid/repository.crt`. The job includes the Aeri icon and neutral website screenshots. Host diagnostics, private configuration, credentials, and signing files stay out of the public output.

## Signing and backup

The `fdroid` GitHub Actions environment permits only the `main` branch and supplies these encrypted secrets:

- `FDROID_KEYSTORE_BASE64` — the repository index keystore.
- `FDROID_KEYSTORE_PASSWORD` — its store password.
- `FDROID_KEY_PASSWORD` — its signing-key password.

The original repository key and passwords are stored outside the checkout in `~/.local/share/aeri-fdroid/`, with directory mode 0700 and file modes 0600. Back up the entire directory privately. This key is separate from the APK release key. Never regenerate it for routine updates or commit its private material.

The workflow decodes the index keystore only into a temporary runner file, removes it on exit, and uploads only the generated website and public repository. Private configuration is created in a restricted temporary directory and removed after indexing. Do not enable shell tracing or publish private environment variables.

## Local verification

Use Python 3.11, Java, GitHub CLI, and Android SDK build-tools on PATH. Install the hash-pinned dependencies in an isolated virtual environment:

```sh
python3.11 -m venv .aeri/fdroid-venv
.aeri/fdroid-venv/bin/pip install --require-hashes -r fdroid/requirements.txt
.aeri/fdroid-venv/bin/python -m unittest discover -s fdroid/tests -v
```

Build the website with `AERI_RELEASE_REPOSITORY=ferivoq/aeri-browser`. Activate the virtual environment and run:

```sh
tools/update-fdroid --release-json website/dist/release.json --site website/dist
```

`--apk /path/to/Aeri-VERSION-arm64.apk` reuses a local copy but still performs all checksum and signature checks. A clean Astro build is required before generating the feed. For another signing machine, `FDROID_KEYSTORE_FILE`, `FDROID_KEYSTORE_PASSWORD`, and `FDROID_KEY_PASSWORD` override the default private local files.

Check the resulting `entry.jar` against the pinned fingerprint, then verify its index digest and package hash. Test repository registration, app metadata and an update in the actual F-Droid client. Inspect the live file hashes and repeat a website deployment to confirm it retains the feed.

## Hosting capacity

Only the latest stable APK is included. Historical releases remain on GitHub Releases. APKs are generated into the Pages artifact and are never committed to Git. The current APK is about 405 MB, while GitHub Pages permits a 1 GB site and has a soft bandwidth limit of 100 GB per month. Roughly 250 full APK downloads would approach that allowance before normal website traffic. Move to suitable static storage/CDN hosting before sustained demand exceeds these limits, preserving the repository key and planning the client migration.

References: [F-Droid repository setup](https://f-droid.org/en/docs/Setup_an_F-Droid_App_Repo/), [repository signing](https://f-droid.org/en/docs/Signing_Process/), [GitHub Pages limits](https://docs.github.com/en/pages/getting-started-with-github-pages/github-pages-limits).
