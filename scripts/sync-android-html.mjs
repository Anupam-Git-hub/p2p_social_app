import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const rootDir = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const distDir = path.join(rootDir, 'dist');
const distIndex = path.join(distDir, 'index.html');
const destDir = path.join(rootDir, 'android', 'app', 'src', 'main', 'assets');

if (!fs.existsSync(distIndex)) {
  console.error('Missing dist/index.html. Run "npm run build" first.');
  process.exit(1);
}

// Recreate assets dir cleanly so stale hashed JS/CSS bundles never pile up
fs.rmSync(destDir, { recursive: true, force: true });
fs.mkdirSync(destDir, { recursive: true });

// Skip PWA service worker & manifest files that are unused inside the native WebView
const shouldSkip = (srcPath) => {
  const name = path.basename(srcPath);
  if (name === 'sw.js' || name === 'manifest.webmanifest') return true;
  if (/^workbox-.*\.js$/.test(name)) return true;
  return false;
};

fs.cpSync(distDir, destDir, {
  recursive: true,
  filter: (src) => !shouldSkip(src),
});

const androidIndexPath = path.join(destDir, 'index.html');
const androidHtml = fs
  .readFileSync(androidIndexPath, 'utf8')
  .replace(/<link\b[^>]*rel=["']manifest["'][^>]*>\s*/gi, '');
fs.writeFileSync(androidIndexPath, androidHtml, 'utf8');

console.log(`Synced Android WebView bundle: ${distDir} -> ${destDir}`);
