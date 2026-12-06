// The original 720px preview is already public. The smaller files are built by
// the screenshot endpoint for gallery cards and the smaller phones in the hero.
export const galleryWidths = [360, 448, 720] as const;
export const heroWidths = [240, 360, 448, 540, 720] as const;
export const heroScreens = new Set(['browsing-floating', 'browsing-classic', 'site-appearance']);
