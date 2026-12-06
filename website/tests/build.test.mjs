import test from 'node:test';
import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { mkdtemp, readFile, rm } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';
import sharp from 'sharp';
import { githubRelease, repository } from './fixtures/release.mjs';

const root = fileURLToPath(new URL('../', import.meta.url));
async function checkPagesBuild(base) {
  const out = await mkdtemp(join(tmpdir(), 'aeri-release-'));
  try {
    execFileSync(process.execPath, [
      '--import', './tests/fixtures/github-api.mjs', './node_modules/astro/bin/astro.mjs',
      'build', '--outDir', out,
    ], {
      cwd: root,
      env: {
        ...process.env, AERI_BASE_PATH: base, AERI_RELEASE_REPOSITORY: repository,
        AERI_RELEASE_TAG: '', GITHUB_TOKEN: 'dummy-build-only',
      },
      stdio: 'pipe',
    });
    const data = githubRelease();
    const website = `https://aeri.ferencmeszaros.hu${base}/`;
    const [home, notes, legacy, metadata] = await Promise.all(['index.html', 'releases/index.html', 'releases.html', 'release.json'].map(name =>
      readFile(join(out, name), 'utf8')
    ));
    assert.ok(legacy.includes(`location.replace("${base}/releases/" + location.search + location.hash)`));
    for (const [html, path] of [[home, '/'], [notes, '/releases/']]) {
      const canonical = `https://aeri.ferencmeszaros.hu${base}${path}`;
      assert.ok(html.includes(`rel="canonical" href="${canonical}"`));
      assert.ok(html.includes(`property="og:url" content="${canonical}"`));
      assert.ok(html.includes(`property="og:image" content="${website}assets/aeri-social.png"`));
      assert.ok(html.includes('name="twitter:card" content="summary_large_image"'));
      assert.ok(html.includes('name="twitter:site" content="@aeribrowser"'));
      assert.ok(html.includes('href="https://x.com/aeribrowser"'));
      assert.ok(!html.includes('content="noindex"'));
      const json = html.match(/<script\b[^>]*type="application\/ld\+json"[^>]*>([\s\S]*?)<\/script>/)?.[1];
      assert.ok(json, 'Expected search-readable structured data');
      const graph = JSON.parse(json)['@graph'];
      const site = graph.find(item => item['@type'] === 'WebSite');
      assert.equal(site.name, 'Aeri Browser');
      assert.equal(site.url, website);
      const publisher = graph.find(item => item['@type'] === 'Organization');
      assert.ok(publisher.sameAs.includes('https://x.com/aeribrowser'));
      const application = graph.find(item => item['@type'] === 'SoftwareApplication');
      assert.equal(application.operatingSystem, 'Android 10 or later');
      assert.equal(application.softwareVersion, '1.2.3');
      assert.equal(application.downloadUrl, data.assets[0].browser_download_url);
      assert.equal(application.offers.price, '0');
      assert.equal(application.aggregateRating, undefined);
      assert.equal(graph.find(item => item['@type'] === 'WebPage').url, canonical);
      assert.ok(html.includes(data.assets[0].browser_download_url));
      assert.ok(html.includes('1.2.3'));
      assert.ok(!html.includes('dummy-build-only'));
      const apkLinks = [...html.matchAll(/href="([^"]+\.apk)"/g)].map(match => match[1]);
      assert.deepEqual(apkLinks, [data.assets[0].browser_download_url]);
      const obtainiumLink = html.match(/href="(https:\/\/apps\.obtainium\.imranr\.dev\/redirect\?[^\"]+)"/)?.[1];
      assert.ok(obtainiumLink, 'Expected an Obtainium import button beside the APK download');
      const deepLink = new URL(obtainiumLink.replaceAll('&amp;', '&')).searchParams.get('r');
      assert.ok(deepLink.startsWith('obtainium://app/'));
      assert.deepEqual(JSON.parse(decodeURIComponent(deepLink.slice('obtainium://app/'.length))), {
        id: 'org.aeribrowser', url: `https://github.com/${repository}`,
        author: repository.split('/')[0], name: 'Aeri Browser',
      });
      assert.ok(html.includes(`src="${base}/assets/obtainium/badge.png"`));
      assert.ok(html.includes('alt="Get it on Obtainium"'));
      const fdroidLink = html.match(/href="(https:\/\/fdroid\.link\/#[^\"]+)"/)?.[1];
      assert.ok(fdroidLink, 'Expected an F-Droid repository installation button');
      const fdroidIdentity = JSON.parse(await readFile(join(root, '../fdroid/repository.json'), 'utf8'));
      // F-Droid Link parses its entire fragment as a repository URL, not a query object.
      const fdroidRepo = new URL(new URL(fdroidLink.replaceAll('&amp;', '&')).hash.slice(1));
      assert.equal(fdroidRepo.origin + fdroidRepo.pathname, fdroidIdentity.url);
      assert.equal(fdroidRepo.searchParams.get('fingerprint'), fdroidIdentity.fingerprint);
      for (const [, url] of html.matchAll(/(?:src|href)="(\/[^"]+)"/g)) {
        assert.ok(url.startsWith(base + '/'), `Unexpected URL outside Pages base: ${url}`);
      }
      const scripts = [...html.matchAll(/<script\b[^>]*\bsrc="([^"]+)"/g)].map(([, src]) => src);
      assert.ok(scripts.length > 0, 'Expected an interactive browser module');
      assert.ok(!/href="[^"]*\.html(?:[#?"])/.test(html), 'Page links must use clean URLs');
      const pageUrl = new URL(base + path, 'https://aeri.example');
      const siteUrl = new URL(base + '/', pageUrl);
      for (const [, href] of html.matchAll(/(?:src|href)="([^"]+)"/g)) {
        const url = new URL(href.replaceAll('&amp;', '&'), pageUrl);
        if (url.origin !== pageUrl.origin || href.startsWith('#')) continue;
        const relative = decodeURIComponent(url.pathname.slice(base.length + 1));
        const file = !relative || relative.endsWith('/') ? relative + 'index.html' : relative;
        await readFile(join(out, file));
      }
      for (const src of scripts) {
        const url = new URL(src, pageUrl);
        assert.equal(url.origin, pageUrl.origin);
        assert.ok(url.pathname.startsWith(siteUrl.pathname));
        const installed = await readFile(join(out, url.pathname.slice(siteUrl.pathname.length)), 'utf8');
        assert.ok(installed.trim().length > 0, `Missing compiled module at ${url.pathname}`);
      }
    }
    assert.ok(notes.includes('Smoother tab navigation.'));
    assert.ok(notes.includes('id="fdroid"'));
    assert.ok(notes.includes(`src="${base}/assets/fdroid-qr.svg"`));
    const robots = await readFile(join(out, 'robots.txt'), 'utf8');
    assert.ok(robots.includes('User-agent: *\nAllow: /'));
    assert.ok(robots.includes(`Sitemap: ${website}sitemap.xml`));
    const sitemap = await readFile(join(out, 'sitemap.xml'), 'utf8');
    assert.deepEqual([...sitemap.matchAll(/<loc>(.*?)<\/loc>/g)].map(([, url]) => url),
      [website, website + 'releases/']);
    const social = await sharp(join(out, 'assets/aeri-social.png')).metadata();
    assert.equal(social.width, 1200);
    assert.equal(social.height, 630);
    for (const size of [96, 180, 512]) {
      const icon = await sharp(join(out, `assets/icons/aeri-${size}.png`)).metadata();
      assert.equal(icon.width, size);
      assert.equal(icon.height, size);
    }
    assert.ok(!notes.includes('<script data-test>fixture()'));
    assert.ok(notes.includes('&lt;script data-test'));
    assert.ok(notes.includes('3 January 2026'));
    assert.ok(notes.includes('ab'.repeat(32)));
    assert.ok(notes.includes('400,000,123'));
    const manifest = JSON.parse(metadata);
    assert.equal(manifest.notes, data.body);
    assert.equal(manifest.version, '1.2.3');
    assert.equal(manifest.download_url, data.assets[0].browser_download_url);
  } finally {
    await rm(out, { recursive: true, force: true });
  }
}

test('project-path release build serves its interactive module, release notes and matching download', () =>
  checkPagesBuild('/sample-browser'));

test('custom-domain release build serves its interactive module, release notes and matching download', () =>
  checkPagesBuild(''));
