import { homeUrl, releasesUrl } from '../data/paths';

export function GET() {
  const urls = [homeUrl, releasesUrl].map(path => new URL(path, import.meta.env.SITE).href);
  return new Response(`<?xml version="1.0" encoding="UTF-8"?>
<urlset xmlns="http://www.sitemaps.org/schemas/sitemap/0.9">
${urls.map(url => `  <url><loc>${url}</loc></url>`).join('\n')}
</urlset>
`, { headers: { 'Content-Type': 'application/xml; charset=utf-8' } });
}
