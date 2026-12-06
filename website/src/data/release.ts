import type { readRelease } from '../../scripts/github-release.mjs';

declare const __AERI_GITHUB_RELEASE__: {
  repository: string | null;
  release: ReturnType<typeof readRelease> | null;
};

const { release: metadata, repository } = __AERI_GITHUB_RELEASE__;
export const repositoryUrl = `https://github.com/${repository ?? 'ferivoq/aeri-browser'}`;
const obtainiumConfig = {
  id: 'org.aeribrowser',
  url: repositoryUrl,
  author: (repository ?? 'ferivoq/aeri-browser').split('/')[0],
  name: 'Aeri Browser',
};
export const obtainiumUrl = `https://apps.obtainium.imranr.dev/redirect?${new URLSearchParams({
  r: `obtainium://app/${encodeURIComponent(JSON.stringify(obtainiumConfig))}`,
})}`;
export const releasesConfigured = repository !== null;
export const device = { architecture: 'ARM64', minAndroid: 10 };
export const release = metadata && {
  ...metadata,
  publishedLabel: new Intl.DateTimeFormat('en-GB', { dateStyle: 'long', timeZone: 'UTC' }).format(new Date(metadata.published)),
  sizeLabel: `${Math.round(metadata.size_bytes / 1_000_000)} MB`,
};
