# Working on the Aeri website

Aeri and this website are developed primarily with AI coding assistants. Human and AI-assisted contributions are welcome. Check the existing implementation and rendered result before claiming a change works.

This guide covers `website/` and supplements [the repository guide](../AGENTS.md). Website-only work uses the commands below. The Android build is needed when the task also changes the browser.

## Project and source map

The site uses Astro components and static output, with CSS and browser JavaScript for interactions. Read [README.md](README.md), `package.json`, and `astro.config.mjs` for the current toolchain and configuration.

| Path | Purpose |
| --- | --- |
| `src/pages/` | Homepage, release notes, legacy redirect, release metadata, and generated screenshot endpoints. |
| `src/layouts/BaseLayout.astro` | Shared document, navigation, appearance bootstrap, and browser script. |
| `src/components/` | Header, footer, icons, appearance controls, and preview sheet. |
| `src/components/home/` | Homepage sections and screenshot gallery. |
| `src/scripts/app.js` | Gallery, navigation, reader, appearance, and sheet interactions. |
| `src/scripts/appearance.js` | Early appearance setup. |
| `src/styles/` | Shared styling, layouts, components, and reader appearance. |
| `src/data/paths.ts` | Base-aware homepage and release URLs. |
| `src/data/screenshots.ts` | Gallery order, labels, and alt text. |
| `scripts/github-release.mjs` | Build-time release lookup and validation. |
| `public/assets/` | Aeri branding and real Android screenshots. |
| `tests/` | Release-data and static-build regression checks. |

## Design and behavior

- Follow the app's visual language using the existing colors, system fonts, icons, rounded surfaces, and bottom sheets.
- Reuse components and established CSS. Keep copy concrete, and use headings and helper text where they help someone navigate or act.
- Describe implemented browser features accurately, including device requirements and optional AI data sharing.
- Use the existing Aeri mark and real, sanitized app screenshots. Keep image credits, captions, and alt text accurate.
- Preserve mobile navigation, visible active sections, gallery autoplay and pause controls, screenshot previews, and working links without JavaScript.
- Keep sheets usable with touch, keyboard, Escape, Back, and Forward. Restore focus and the previous scroll position when dismissing them.
- Keep animations responsive and support `prefers-reduced-motion`. Check opening, closing, and interrupted transitions.
- Maintain the website's existing privacy behavior, including locally served assets and the absence of analytics and tracking cookies.

## Routes and assets

- Use the clean routes `/` and `/releases/`. Astro's build uses directory output.
- Import `homeUrl` and `releasesUrl` from `src/data/paths.ts` for navigation. Build shared asset URLs from `import.meta.env.BASE_URL`.
- Keep both custom-domain root hosting and a configured GitHub Pages project subpath working.
- Preserve `src/pages/releases.html.ts` so old `/releases.html` links redirect with their query string and section anchor.
- Verify direct visits, reloads, cross-page links, icons, the favicon, and browser Back on nested routes.

## Development and checks

Run these commands from `website/` with the Node.js version required by `package.json`.

```sh
npm ci
npm run dev
npm test
npm run check
npm run build
npm run preview
```

Use the checks relevant to the task. Documentation-only changes need link and diff checks. For site behavior or routing, run the tests and Astro check, then inspect the production build in desktop and mobile browsers.

Without release environment variables, a local build shows a source-only preview and works offline. To check actual release content, build with `AERI_RELEASE_REPOSITORY=ferivoq/aeri-browser`. Set `AERI_RELEASE_TAG` to an existing version tag when a reproducible release preview is useful.

For changes affecting performance, accessibility, SEO, or page structure, run `npm run audit:lighthouse`. Set `CHROME_PATH` when needed. The existing script checks the homepage and release notes on desktop and mobile, and requires 100 in all four categories. Inspect reported failures and keep the checks meaningful.

Run `git diff --check` before handing off. Report any browser flows or production checks that could not be completed.

## Downloads and deployment

- Keep release lookup at build time. The homepage, notes, and `release.json` must describe the same validated GitHub Release and uploaded ARM64 APK.
- Reuse `scripts/github-release.mjs` for validation. Keep release bodies escaped and keep build tokens out of generated pages, logs, and commits.
- Read [../docs/RELEASING.md](../docs/RELEASING.md) and the workflows under `../.github/workflows/` before changing publication behavior.
- The live site is [aeri.ferencmeszaros.hu](https://aeri.ferencmeszaros.hu/). Pages configuration supplies the deployed base path.
- Release events dispatch the website workflow on the default branch. This avoids GitHub Pages serving an older artifact when a release shares an already deployed commit.
- After an authorized deployment, verify the live routes, interactive script, release version, APK link, and checksum. A successful Actions run is one check; the publicly served files also need verification.
- Preserve the signed F-Droid feed in every production deployment. The workflow indexes the same stable APK as the site after Astro builds. Keep its private signing environment out of public artifacts and retain the identity in `../fdroid/repository.json`; see [../docs/FDROID.md](../docs/FDROID.md).
