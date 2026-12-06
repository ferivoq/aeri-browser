# An Aeri F-Droid repository

Investigation, 6 December 2026. This is a proposed distribution channel. No repository has been published and no new signing key has been generated.

## Recommended approach

Publish a signed binary repository at `https://aeri.ferencmeszaros.hu/fdroid/repo/`. Users would add it to F-Droid once through a website button or QR code containing the repository URL and certificate fingerprint, then receive Aeri updates through their client.

Reuse the exact ARM64 APK already published on GitHub Releases. F-Droid supports custom repositories of prebuilt APKs, so generating this feed would not need another Chromium build. This would be an independently maintained Aeri repository; inclusion in the main f-droid.org repository is a separate process.

Keep the existing Android package and release signature. A separate, persistent repository key signs the index. The APK signing key stays outside CI; the indexing job only needs the repository key. Back up that key and keep its private material and passwords out of source, logs, caches, and public artifacts. For automated indexing, use a protected GitHub Actions environment for its secrets.

References: [F-Droid repository setup](https://f-droid.org/en/docs/Setup_an_F-Droid_App_Repo/), [index and APK signing](https://f-droid.org/en/docs/Signing_Process/).

## Release workflow

Extend the existing release-to-website workflow with an indexing step:

1. Resolve the latest stable GitHub Release using the existing release validator. Download its uploaded ARM64 APK and verify its SHA-256, `org.aeribrowser` package, version, architecture, and release certificate against `build/release.version`.
2. Maintain app metadata in `metadata/org.aeribrowser.yml`, including the description, website, source, issue tracker, license, screenshots, and current stable Android version code. Exclude draft and prerelease builds from the stable feed.
3. Use a pinned version of `fdroidserver`. Initialize the repository and generate its permanent index key once in private preparation. On subsequent jobs, restore that same key from protected secrets and run `fdroid update` against the already signed APK and maintained metadata. Do not re-sign the APK or create a fresh repository identity on each run.
4. Copy only the generated public `repo/` contents into the Astro deployment artifact at `fdroid/repo/`. Exclude the keystore, passwords, private configuration, caches, and intermediate files. Disable optional generated APK symlinks if the Pages artifact rejects them.
5. Deploy the site and repository together through the existing Pages workflow. Every subsequent website deployment must include the feed, so a site-only update cannot delete it. Keep the existing deployment intact if download validation or indexing fails.
6. Publish an Add to F-Droid button and QR code only after checking the feed in an actual F-Droid client. Include the verified repository fingerprint in both.

The initial local preparation follows the documented `fdroid init` → add signed APK and metadata → `fdroid update` flow. The [current example configuration](https://gitlab.com/fdroid/fdroidserver/-/blob/master/examples/config.yml) documents `repo_url`, repository identity, key configuration, archive behavior, and `make_current_version_link`. Pin the selected tool version and verify its exact configuration during implementation.

## Hosting capacity

The current release is 405,147,295 bytes, and the website is approximately 5 MB. GitHub Pages permits a maximum published site size of 1 GB and has a soft bandwidth limit of 100 GB per month. A single current APK and its indexes fit; three APKs of this size would exceed the site limit. Around 240–260 complete APK downloads alone would approach the monthly bandwidth allowance, before normal site traffic.

Start with only the latest stable APK in the Pages feed. Keep historical downloads on GitHub Releases and omit an F-Droid archive from Pages. Do not commit the APK into Git. The deployment job should enforce a total artifact size budget before uploading.

This is suitable for a small initial audience. If downloads grow, move the static repository to storage/CDN hosting with enough capacity and preserve the repository key. The feed URL or mirrors and clients' migration path need explicit planning before that move. A continuously running application server is unnecessary.

Reference: [GitHub Pages limits](https://docs.github.com/en/pages/getting-started-with-github-pages/github-pages-limits).

## Acceptance checks before launch

- Add the fingerprint-pinned repository in the F-Droid client and verify its name, icon, app description, screenshots, version, minimum Android version, and ARM64 compatibility.
- Install the existing public release, then update it through F-Droid using a newer signed public version. Confirm the Android signer matches and browsing data survives.
- Confirm the APK bytes and checksum served by the repository match the corresponding GitHub Release asset.
- Reject a wrong package, wrong signer, checksum mismatch, stale version code, or invalid index signature without replacing the public repository.
- Refresh the website independently and check that the repository files remain available. Confirm that deployment artifacts contain no private configuration or keys.
- Exercise a complete release-triggered indexing/deployment run on the chosen CI runner. Its runtime and memory requirements have not been measured in this investigation.
