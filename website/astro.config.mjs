import { defineConfig } from 'astro/config';
import { resolveRelease } from './scripts/github-release.mjs';

const base = process.env.AERI_BASE_PATH || '/';
if (!/^\/(?:[A-Za-z0-9_-][A-Za-z0-9._-]*\/?)*$/.test(base)) {
  throw new Error('AERI_BASE_PATH must be a site path such as /aeribrowser.');
}
const metadata = await resolveRelease(process.env);

export default defineConfig({
  site: 'https://aeri.ferencmeszaros.hu',
  base,
  output: 'static',
  trailingSlash: 'always',
  build: {
    format: 'directory',
    inlineStylesheets: 'always',
  },
  vite: { define: { __AERI_GITHUB_RELEASE__: JSON.stringify(metadata) } },
});
