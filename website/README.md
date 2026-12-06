# Aeri website

The website for [Aeri Browser](https://github.com/ferivoq/aeri-browser) is built with Astro and served as static HTML. The homepage and release notes share a layout, navigation and appearance controls. The gallery, feature groups and FAQ live in `src/components/home/`. The site uses system fonts and loads its assets locally.

Aeri, including this website, is developed primarily with AI coding assistants. Read [AGENTS.md](AGENTS.md) for contributor guidance on the design, components, routes, checks, and deployment.

## Local previews

Use Node.js 22.23.4 or newer. Run `npm ci` once, then `npm run dev` for the development server. Run `npm run check` to validate the Astro templates and TypeScript. To preview the production files, run `npm run build` followed by `npm run preview`. The homepage uses `/` and release notes use `/releases/`. The static build emits `index.html` and `releases/index.html`; existing `/releases.html` links redirect to the clean URL, including their query string and section.

Run `npm test` for the release-data checks. Without release settings, local builds work offline and display a source-only preview.

## Lighthouse

Run `npm run audit:lighthouse` with Chrome or Chromium installed. Set `CHROME_PATH` if your browser is in a nonstandard location. The command builds the site, starts a temporary local server, tests both pages using Lighthouse’s mobile and desktop profiles, and saves the four HTML reports in `qa/lighthouse/`. It exits with an error if any Performance, Accessibility, Best Practices or SEO score falls below 100.

## Update the download

Set `AERI_RELEASE_REPOSITORY=owner/repository` before `npm run build`. Astro reads the latest published stable release from GitHub during the build. Its tag supplies the app version. A tag such as `v1.2.3` must include exactly one uploaded `Aeri-1.2.3-arm64.apk` with a GitHub SHA-256 digest and byte size. The homepage, release notes and generated `release.json` use that same asset. Screenshots, navigation and downloads run as static pages.

Use `AERI_RELEASE_TAG=v1.2.3` for a specific release. A named pre-release is labelled on both pages. Drafts are excluded. Before the first stable release, a configured, accessible repository shows a link to its releases and no APK. A missing named release, authentication failure, network error or invalid APK metadata fails the build so the previous deployment can remain live.

`GITHUB_TOKEN` is optional for public repositories. A workflow token with read access to repository contents can avoid unauthenticated rate limits. The token is used only for the build-time GitHub API request. Release bodies are rendered as escaped text with their original line breaks. The release page also links to GitHub’s formatted notes.

The homepage and release page also offer the official Obtainium badge. `ObtainiumButton.astro` uses the same configured GitHub repository as the release lookup and imports the public `org.aeribrowser` package into Obtainium. Its HTTPS redirect opens Obtainium when available and offers installation help otherwise. The badge is served locally, with its source and license in `public/THIRD_PARTY_NOTICES.txt`.

`FdroidButton.astro` links to Aeri's own fingerprint-pinned F-Droid repository. The release page includes its QR code and manual installation details. The production workflow generates the signed feed into `dist/fdroid/repo/` after the Astro build, using the same stable release metadata. Keep site and feed in one deployment artifact. See [the repository guide](../docs/FDROID.md) for signing, verification, and hosting limits.

## Screenshot provenance

The December 2026 gallery uses screenshots from a physical Android phone running Aeri. The hero shows the same page at the same scroll position with each bottom bar style.

Bookmarks shows the Art shelf space with its Japanese prints folder expanded. Read Later shows public museum, Wikipedia and NASA pages. The AI screenshot shows a summary of *The Great Wave off Kanagawa* generated on the phone using Android AICore.

Screenshots live in `public/assets/screens/`, with 1272 × 2800 originals for the gallery viewer in `full/`. Astro builds smaller WebP variants for the hero and gallery. Add gallery captions and alt text in `src/data/screenshots.ts`.

The SVG uses Aeri’s existing launcher mark and colours. Website content is based on the implemented product features, existing documentation and verified build metadata. Platform and optional AI limitations are stated in the compatibility notes.

Native interface icons in `public/assets/aeri-icons.svg` are converted from the app’s Android vector drawables. Their notices are included in `public/THIRD_PARTY_NOTICES.txt`.

## Hosting

The release workflow reads the deployed base path from GitHub Pages. On [Aeri’s custom domain](https://aeri.ferencmeszaros.hu/) the site is served at the root. Re-run the workflow after changing the Pages domain. Published releases refresh the site automatically. For a local project-path preview, set `AERI_BASE_PATH=/your-repository` before building.

## Branding and search metadata

`src/components/SiteMetadata.astro` supplies page titles, descriptions, canonical URLs, Open Graph and X cards, and structured data for the website, project, creator, and Android app. The official X account is [@aeribrowser](https://x.com/aeribrowser). Keep these identities consistent with visible content.

`site` in `astro.config.mjs` defines the production origin. Base-aware endpoints generate `sitemap.xml` for the homepage and release notes and advertise it through `robots.txt`. The legacy HTML redirect stays out of the sitemap.

The share image and PNG icons are committed static assets. Run `npm run assets:branding` to recreate them from the original SVG logo and real phone screenshots. The script also emits `public/favicon.ico`. The social image is 1200 × 630 pixels and uses the same purple-and-mint branding as the browser.

After deployment, verify the live metadata, image, icons, sitemap, and robots file. Search Console verification and requests for indexing require access to the site owner's Google account. These files help search engines discover and understand the site; indexing and search-result appearance remain controlled by the search engines.
