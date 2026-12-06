import type { APIRoute } from 'astro';
import { releasesUrl } from '../data/paths';

export const GET: APIRoute = () => new Response(`<!doctype html>
<html lang="en">
<head>
  <meta charset="utf-8">
  <title>Release notes · Aeri Browser</title>
  <script>location.replace(${JSON.stringify(releasesUrl)} + location.search + location.hash);</script>
  <meta http-equiv="refresh" content="0;url=${releasesUrl}">
  <meta name="robots" content="noindex">
  <link rel="canonical" href="${releasesUrl}">
</head>
<body><a href="${releasesUrl}">Open Aeri release notes</a></body>
</html>`, { headers: { 'Content-Type': 'text/html; charset=utf-8' } });
