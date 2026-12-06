import { device, release } from '../data/release';

export function GET() {
  const metadata = release && {
    version: release.version, tag: release.tag, prerelease: release.prerelease, published: release.published,
    notes: release.notes, release_url: release.release_url, download_url: release.download_url,
    filename: release.filename, architecture: 'arm64-v8a', min_android: String(device.minAndroid),
    size_bytes: release.size_bytes, sha256: release.sha256,
  };
  return Response.json(metadata);
}
