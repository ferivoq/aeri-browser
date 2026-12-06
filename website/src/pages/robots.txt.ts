import { homeUrl } from '../data/paths';

export function GET() {
  const website = new URL(homeUrl, import.meta.env.SITE);
  const sitemap = new URL('sitemap.xml', website);
  return new Response(`User-agent: *
Allow: /

Sitemap: ${sitemap.href}
`, { headers: { 'Content-Type': 'text/plain; charset=utf-8' } });
}
