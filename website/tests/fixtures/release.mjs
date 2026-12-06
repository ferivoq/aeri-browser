export const repository = 'sample-org/sample-browser';
export function githubRelease(tag = 'v1.2.3', prerelease = false) {
  const name = `Aeri-${tag.replace(/^v/, '')}-arm64.apk`;
  return {
    tag_name: tag, draft: false, prerelease, published_at: '2026-01-03T08:30:00Z',
    body: '## Browsing\n- Smoother tab navigation.\n\n<script data-test>fixture()</script>',
    assets: [{
      state: 'uploaded', name, size: 400000123, digest: 'sha256:' + 'ab'.repeat(32),
      browser_download_url: `https://github.com/${repository}/releases/download/${tag}/${name}`,
    }],
  };
}
