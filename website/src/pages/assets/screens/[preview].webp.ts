import { readdir } from 'node:fs/promises';
import { resolve } from 'node:path';
import type { APIRoute } from 'astro';
import sharp from 'sharp';
import { galleryWidths, heroWidths, heroScreens } from '../../../data/screen-sizes';

const screens = resolve('public/assets/screens');

export async function getStaticPaths() {
  const files = await readdir(screens);
  return files.filter(file => file.endsWith('.webp')).flatMap(file => {
    const name = file.slice(0, -5);
    const widths = heroScreens.has(name) ? heroWidths : galleryWidths;
    return widths.filter(width => width < 720).map(width => ({
      params: { preview: `${name}-${width}` },
      props: { file, width },
    }));
  });
}

export const GET: APIRoute = async ({ props: { file, width } }) => {
  const bytes = await sharp(resolve(screens, file)).resize({ width }).webp({ quality: 83 }).toBuffer();
  return new Response(new Uint8Array(bytes), { headers: { 'Content-Type': 'image/webp' } });
};
