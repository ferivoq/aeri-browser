import test from 'node:test';
import assert from 'node:assert/strict';
import { readRelease, resolveRelease } from '../scripts/github-release.mjs';
import { repository, githubRelease } from './fixtures/release.mjs';

test('build reads the designated stable release and its own uploaded ARM64 asset', async () => {
  const data = githubRelease();
  data.assets.unshift({ name: 'Aeri-1.2.3-x86.apk' });
  const result = await resolveRelease({ AERI_RELEASE_REPOSITORY: repository }, async (url, options) => {
    assert.equal(url, `https://api.github.com/repos/${repository}/releases/latest`);
    assert.equal(options.redirect, 'error');
    return Response.json(data);
  });
  assert.equal(result.repository, repository);
  const release = result.release;
  assert.equal(release.version, '1.2.3');
  assert.equal(release.prerelease, false);
  assert.equal(release.notes, data.body);
  assert.equal(release.published, data.published_at);
  assert.equal(release.download_url, data.assets[1].browser_download_url);
  assert.equal(release.filename, data.assets[1].name);
  assert.equal(release.size_bytes, 400000123);
  assert.equal(release.sha256, 'ab'.repeat(32));
  assert.equal(release.x86_64, null);
});

test('exposes an independently validated x86-64 APK alongside the default ARM64 APK', () => {
  const data = githubRelease();
  const arm64 = data.assets[0];
  const x86 = {
    ...arm64,
    name: arm64.name.replace('arm64', 'x86_64'),
    browser_download_url: arm64.browser_download_url.replace('arm64', 'x86_64'),
    digest: `sha256:${'cd'.repeat(32)}`,
  };
  data.assets.push(x86);
  const release = readRelease(data, repository);
  assert.equal(release.download_url, arm64.browser_download_url);
  assert.equal(release.x86_64.download_url, x86.browser_download_url);
  assert.equal(release.x86_64.sha256, 'cd'.repeat(32));
  x86.browser_download_url = arm64.browser_download_url;
  assert.throws(() => readRelease(data, repository));
});

test('pre-releases require an explicit matching tag; drafts stay unavailable', async () => {
  const tag = 'v1.2.4-rc.1';
  const data = githubRelease(tag, true);
  assert.throws(() => readRelease(data, repository));
  assert.throws(() => readRelease(data, repository, 'v1.2.3'));
  const { release } = await resolveRelease({ AERI_RELEASE_REPOSITORY: repository, AERI_RELEASE_TAG: tag }, async url => {
    assert.equal(url, `https://api.github.com/repos/${repository}/releases/tags/${tag}`);
    return Response.json(data);
  });
  assert.equal(release.prerelease, true);
  data.draft = true;
  assert.throws(() => readRelease(data, repository, tag));
});

test('does not publish inconsistent asset metadata', () => {
  for (const change of [
    d => { d.assets = []; },
    d => { d.assets.push(d.assets[0]); },
    d => { d.assets[0].digest = null; },
    d => { d.assets[0].size = -1; },
    d => { d.assets[0].state = 'new'; },
    d => { d.assets[0].browser_download_url = d.assets[0].browser_download_url.replace('/download/v1.2.3/', '/download/v1.0.0/'); },
    d => { d.assets[0].browser_download_url = d.assets[0].browser_download_url.replace('github.com', 'example.org'); },
    d => { d.assets[0].browser_download_url += '?token=sample'; },
    d => { d.assets[0].browser_download_url = d.assets[0].browser_download_url.replace(repository, 'other/repository'); },
    d => { d.published_at = 'not-a-date'; },
  ]) {
    const data = githubRelease();
    change(data);
    assert.throws(() => readRelease(data, repository));
  }
});

test('builds a source-only page if offline or if an accessible repository has no latest release', async () => {
  const offline = await resolveRelease({}, () => { throw new Error('Unexpected request'); });
  assert.deepEqual(offline, { repository: null, release: null });
  const noRelease = await resolveRelease({ AERI_RELEASE_REPOSITORY: repository }, async url =>
    url.endsWith('/latest') ? new Response(null, { status: 404 }) : Response.json({ full_name: repository })
  );
  assert.deepEqual(noRelease, { repository, release: null });
});

test('deployment errors and missing requested tags stop the build', async () => {
  const env = { AERI_RELEASE_REPOSITORY: repository };
  for (const status of [403, 404, 429, 500]) {
    await assert.rejects(resolveRelease(env, async () => new Response(null, { status })));
  }
  await assert.rejects(resolveRelease({ ...env, AERI_RELEASE_TAG: 'v1.2.4' }, async () => new Response(null, { status: 404 })));
  await assert.rejects(resolveRelease({ AERI_RELEASE_TAG: 'v1.2.4' }));
  await assert.rejects(resolveRelease({ AERI_RELEASE_REPOSITORY: '../../foo' }));
});
