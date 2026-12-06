import { mkdir, writeFile } from 'node:fs/promises';
import { preview } from 'astro';
import { launch } from 'chrome-launcher';
import lighthouse from 'lighthouse';
import desktop from 'lighthouse/core/config/desktop-config.js';

const categories = ['performance', 'accessibility', 'best-practices', 'seo'];
const reports = 'qa/lighthouse';
await mkdir(reports, { recursive: true });
const server = await preview({ server: { host: '127.0.0.1', port: 0 } });

try {
  for (const page of ['index', 'releases']) {
    for (const device of ['mobile', 'desktop']) {
      const browser = await launch({ chromeFlags: ['--headless', '--disable-dev-shm-usage'] });
      try {
        const url = `http://127.0.0.1:${server.port}/${page === 'index' ? '' : page + '/'}`;
        const result = await lighthouse(url, {
          port: browser.port,
          onlyCategories: categories,
          output: 'html',
          logLevel: 'error',
        }, device === 'desktop' ? desktop : undefined);
        if (!result || result.lhr.runtimeError) {
          throw new Error(result?.lhr.runtimeError?.message ?? 'Lighthouse returned no report');
        }
        await writeFile(`${reports}/${page}-${device}.html`, result.report);
        console.log(page, device, Object.fromEntries(categories.map(id => {
          const score = result.lhr.categories[id].score;
          if (score !== 1) process.exitCode = 1;
          return [id, score === null ? 'unscored' : Math.round(score * 100)];
        })));
      } finally {
        browser.kill();
      }
    }
  }
} finally {
  await server.stop();
}
