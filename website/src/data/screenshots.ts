interface Screenshot {
  slug: string;
  icon: string;
  title: string;
  shortTitle?: string;
  alt: string;
}

export const screenshots: Screenshot[] = [
  {
    slug: "bookmarks",
    icon: "bookmark",
    title: "Bookmarks",
    alt: "The Art shelf bookmark space slides over The Great Wave. Its Japanese prints folder is open to show three saved pages with their favicons.",
  },
  {
    slug: "read-later",
    icon: "history",
    title: "Read Later",
    alt: "Read Later with Unread selected. Saved pages include MoMA’s The Starry Night, The Bedroom at the Art Institute of Chicago and NASA’s Saturn.",
  },
  {
    slug: "tabs",
    icon: "tabs",
    title: "Tabs",
    alt: "Aeri’s tab overview with The Starry Night in the center and The Great Wave visible on the left.",
  },
  {
    slug: "reader",
    icon: "reader",
    title: "Reader",
    alt: "Reader Mode with sepia paper, serif type and the font, colour and size controls open.",
  },
  {
    slug: "ai-summary",
    icon: "sparkle",
    title: "AI summary",
    alt: "A completed on-device summary of The Great Wave off Kanagawa with its page preview and sections on the artwork and its style.",
  },
  {
    slug: "image-preview",
    icon: "image",
    title: "Image preview",
    alt: "Van Gogh’s The Starry Night open in Aeri’s image preview sheet over the article.",
  },
  {
    slug: "site-appearance",
    icon: "appearance",
    title: "Site appearance",
    shortTitle: "Appearance",
    alt: "A blue tint applied to the Wikipedia page for The Great Wave, with Aeri’s site colour palette open below the print.",
  },
  {
    slug: "find-on-page",
    icon: "find",
    title: "Find on page",
    shortTitle: "Find",
    alt: "The Find bar shows the first of 135 matches for Van Gogh, highlighted in the article above.",
  },
  {
    slug: "settings",
    icon: "settings",
    title: "Settings",
    alt: "Aeri Settings with a search field and controls for wallpaper colours, the bottom bar, search shortcuts and passkeys.",
  },
];
