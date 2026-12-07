const api = 'https://api.github.com';
const versionTag = /^v?((?:0|[1-9]\d*)(?:\.(?:0|[1-9]\d*)){2,3}(?:-[0-9A-Za-z]+(?:[.-][0-9A-Za-z]+)*)?)$/;

export function readRelease(data, repository, requestedTag) {
  const match = versionTag.exec(data?.tag_name);
  if (!match || data.draft !== false || typeof data.prerelease !== 'boolean') {
    throw new Error('Expected a published, version-tagged GitHub release.');
  }
  const [tag, version] = match;
  const prerelease = data.prerelease || version.includes('-');
  if (requestedTag ? tag !== requestedTag : prerelease) {
    throw new Error('The GitHub release does not match the requested tag or stable channel.');
  }
  if (typeof data.published_at !== 'string' || !Number.isFinite(Date.parse(data.published_at))) {
    throw new Error('Missing GitHub release publication date.');
  }
  if (data.body != null && typeof data.body !== 'string') throw new Error('Invalid release notes.');

  const arm64 = readAsset(data.assets, repository, tag, `Aeri-${version}-arm64.apk`);
  const x86_64 = readAsset(data.assets, repository, tag, `Aeri-${version}-x86_64.apk`, false);
  return {
    version, tag, prerelease, published: data.published_at, notes: data.body?.trim() || '',
    release_url: `https://github.com/${repository}/releases/tag/${tag}`,
    ...arm64, x86_64,
  };
}

function readAsset(assets, repository, tag, filename, required = true) {
  const matches = assets?.filter(asset => asset.name === filename) ?? [];
  if (!required && matches.length === 0) return null;
  if (matches.length !== 1 || matches[0].state !== 'uploaded') {
    throw new Error(`The release must include one uploaded ${filename}.`);
  }
  const asset = matches[0];
  const digest = /^sha256:([a-f0-9]{64})$/i.exec(asset.digest);
  if (!Number.isSafeInteger(asset.size) || asset.size <= 0 || !digest) {
    throw new Error(`GitHub must report the size and SHA-256 digest of ${filename}.`);
  }

  // Accept only this repository's versioned GitHub download, never a body link.
  const link = new URL(asset.browser_download_url);
  const [, owner, repo, ...path] = link.pathname.split('/');
  if (link.origin !== 'https://github.com' || link.username || link.password || link.search || link.hash ||
      `${owner}/${repo}`.toLowerCase() !== repository.toLowerCase() ||
      path.join('/') !== `releases/download/${tag}/${filename}`) {
    throw new Error('The APK download URL does not match the release, repository and asset name.');
  }
  return { filename, download_url: link.href, size_bytes: asset.size, sha256: digest[1].toLowerCase() };
}

export async function resolveRelease(env, request = fetch) {
  const repository = env.AERI_RELEASE_REPOSITORY;
  const requestedTag = env.AERI_RELEASE_TAG || undefined;
  if (!repository) {
    if (requestedTag) throw new Error('AERI_RELEASE_TAG requires AERI_RELEASE_REPOSITORY.');
    return { repository: null, release: null };
  }
  if (!/^[\w.-]+\/[\w.-]+$/.test(repository) || repository.split('/').some(part => part === '.' || part === '..')) {
    throw new Error('AERI_RELEASE_REPOSITORY must be owner/repository.');
  }
  if (requestedTag && !versionTag.test(requestedTag)) throw new Error('AERI_RELEASE_TAG must be a version tag.');

  const repoUrl = `${api}/repos/${repository}`;
  const headers = { Accept: 'application/vnd.github+json', 'X-GitHub-Api-Version': '2022-11-28' };
  if (env.GITHUB_TOKEN) headers.Authorization = `Bearer ${env.GITHUB_TOKEN}`;
  const get = path => request(repoUrl + path, { headers, redirect: 'error', signal: AbortSignal.timeout(20000) });
  const result = await get(requestedTag ? `/releases/tags/${requestedTag}` : '/releases/latest');
  if (result.status === 404 && !requestedTag) {
    // GitHub also returns 404 for inaccessible repositories; don't mask a broken deployment.
    const repo = await get('');
    if (repo.ok) return { repository, release: null };
    throw new Error(`Cannot read GitHub repository ${repository} (HTTP ${repo.status}).`);
  }
  if (!result.ok) throw new Error(`Cannot read GitHub release for ${repository} (HTTP ${result.status}).`);
  return { repository, release: readRelease(await result.json(), repository, requestedTag) };
}
