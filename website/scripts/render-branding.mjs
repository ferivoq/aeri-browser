import { mkdir, readFile, writeFile } from 'node:fs/promises';
import { fileURLToPath } from 'node:url';
import sharp from 'sharp';

const assets = new URL('../public/assets/', import.meta.url);
const logo = await readFile(new URL('aeri.svg', assets));
await mkdir(new URL('icons/', assets), { recursive: true });

for (const size of [96, 180, 512]) {
  await sharp(logo).resize(size, size).png().toFile(
    fileURLToPath(new URL(`icons/aeri-${size}.png`, assets)),
  );
}

// An ICO directory containing one 48px PNG image.
const icon = await sharp(logo).resize(48, 48).ensureAlpha().png().toBuffer();
const iconHeader = Buffer.alloc(22);
iconHeader.writeUInt16LE(1, 2);
iconHeader.writeUInt16LE(1, 4);
iconHeader[6] = 48;
iconHeader[7] = 48;
iconHeader.writeUInt16LE(1, 10);
iconHeader.writeUInt16LE(32, 12);
iconHeader.writeUInt32LE(icon.length, 14);
iconHeader.writeUInt32LE(iconHeader.length, 18);
await writeFile(new URL('../favicon.ico', assets), Buffer.concat([iconHeader, icon]));

async function screenshot(name) {
  const image = await readFile(new URL(`screens/${name}.webp`, assets));
  const png = await sharp(image).png().toBuffer();
  return `data:image/png;base64,${png.toString('base64')}`;
}

const [browsing, bookmarks] = await Promise.all([
  screenshot('browsing-floating'),
  screenshot('bookmarks'),
]);
const logoImage = `data:image/svg+xml;base64,${logo.toString('base64')}`;
const preview = `<svg xmlns="http://www.w3.org/2000/svg" width="1200" height="630" viewBox="0 0 1200 630">
  <defs>
    <linearGradient id="purple" x1="0" y1="0" x2="1" y2="1">
      <stop offset="0" stop-color="#302645"/>
      <stop offset="1" stop-color="#3b2f69"/>
    </linearGradient>
    <clipPath id="browsing"><rect width="230" height="506.32" rx="22"/></clipPath>
    <clipPath id="bookmarks"><rect width="215" height="473.30" rx="22"/></clipPath>
    <filter id="shadow" x="-30%" y="-20%" width="160%" height="150%">
      <feDropShadow dx="0" dy="14" stdDeviation="12" flood-opacity=".22"/>
    </filter>
  </defs>
  <rect width="1200" height="630" fill="#202127"/>
  <path d="M280 630C365 325 572 103 874 0H1200V630Z" fill="url(#purple)"/>
  <image href="${logoImage}" x="72" y="207" width="100" height="100"/>
  <g font-family="Roboto, Arial, sans-serif" fill="#f5f3ff">
    <text x="192" y="298" font-size="112" font-weight="700" letter-spacing="-4">Aeri</text>
    <text x="72" y="366" font-size="29">Open-source browser for Android</text>
    <text x="72" y="414" font-size="26" fill="#84e4dc">aeri.ferencmeszaros.hu</text>
  </g>
  <g transform="translate(892 87) rotate(7 107.5 236.65)">
    <rect width="215" height="473.30" rx="22" fill="#191a21" filter="url(#shadow)"/>
    <image href="${bookmarks}" width="215" height="473.30" clip-path="url(#bookmarks)"/>
  </g>
  <g transform="translate(685 68) rotate(-5 115 253.16)">
    <rect width="230" height="506.32" rx="22" fill="#191a21" filter="url(#shadow)"/>
    <image href="${browsing}" width="230" height="506.32" clip-path="url(#browsing)"/>
  </g>
</svg>`;
await sharp(Buffer.from(preview)).png().toFile(fileURLToPath(new URL('aeri-social.png', assets)));
console.log('Rendered Aeri social preview, PNG icons, and favicon from the original assets.');
