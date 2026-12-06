import test from 'node:test';
import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { mkdtemp, readFile, rm } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { githubRelease, repository } from './fixtures/release.mjs';

const root = fileURLToPath(new URL('../', import.meta.url));
test('GitHub Pages build serves escaped release notes and the matching download under a project path', async () => {
  const out = await mkdtemp(join(tmpdir(), 'aeri-release-'));
  try {
    execFileSync(process.execPath, [
      '--import', './tests/fixtures/github-api.mjs', './node_modules/astro/bin/astro.mjs',
      'build', '--outDir', out,
    ], {
      cwd: root,
      env: {
        ...process.env, AERI_BASE_PATH: '/sample-browser', AERI_RELEASE_REPOSITORY: repository,
        AERI_RELEASE_TAG: '', GITHUB_TOKEN: 'dummy-build-only',
      },
      stdio: 'pipe',
    });
    const data = githubRelease();
    const [home, notes, metadata] = await Promise.all(['index.html', 'releases.html', 'release.json'].map(name =>
      readFile(join(out, name), 'utf8')
    ));
    for (const html of [home, notes]) {
      assert.ok(html.includes(data.assets[0].browser_download_url));
      assert.ok(html.includes('1.2.3'));
      assert.ok(!html.includes('dummy-build-only'));
      const apkLinks = [...html.matchAll(/href="([^"]+\.apk)"/g)].map(match => match[1]);
      assert.deepEqual(apkLinks, [data.assets[0].browser_download_url]);
      for (const [, url] of html.matchAll(/(?:src|href)="(\/[^"]+)"/g)) {
        assert.ok(url.startsWith('/sample-browser/'), `Unexpected URL outside Pages base: ${url}`);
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
});
