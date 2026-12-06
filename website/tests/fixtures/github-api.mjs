import { githubRelease, repository } from './release.mjs';

// A build-only fixture for the release-site integration test.
const originalFetch = globalThis.fetch;
globalThis.fetch = async (input, init) => {
  const url = typeof input === 'string' ? input : input.url ?? input.toString();
  if (url === `https://api.github.com/repos/${repository}/releases/latest`) {
    return Response.json(githubRelease());
  }
  if (url.startsWith('https://api.github.com/')) throw new Error('Unexpected GitHub request in fixture build');
  return originalFetch(input, init);
};
