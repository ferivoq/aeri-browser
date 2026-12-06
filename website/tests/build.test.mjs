import test from 'node:test';
import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { mkdtemp, readFile, rm } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';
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
    const [home, notes, legacy, metadata] = await Promise.all(['index.html', 'releases/index.html', 'releases.html', 'release.json'].map(name =>
      readFile(join(out, name), 'utf8')
    ));
    assert.ok(legacy.includes(`location.replace("${base}/releases/" + location.search + location.hash)`));
    for (const [html, path] of [[home, '/'], [notes, '/releases/']]) {
      assert.ok(html.includes(data.assets[0].browser_download_url));
      assert.ok(html.includes('1.2.3'));
      assert.ok(!html.includes('dummy-build-only'));
      const apkLinks = [...html.matchAll(/href="([^"]+\.apk)"/g)].map(match => match[1]);
      assert.deepEqual(apkLinks, [data.assets[0].browser_download_url]);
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
