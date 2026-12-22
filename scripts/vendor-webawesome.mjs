// Copies the parts of Web Awesome the setup page uses into src/main/resources/ui/wa, the Font
// Awesome Free icons it shows into src/main/resources/ui/icons, and its typeface (IBM Plex) into
// src/main/resources/ui/fonts. Run it after changing a version, the component list or the icons:
//
//   npm install --prefix /tmp/wa @awesome.me/webawesome@3.16.0 @fortawesome/fontawesome-free@7 \
//     @fontsource/ibm-plex-sans@5.3.1 @fontsource/ibm-plex-mono@5.3.2
//   node scripts/vendor-webawesome.mjs /tmp/wa/node_modules
//
// Only what the page imports is copied (the module graph is walked from the entry points), so the
// jar carries no code the page does not load. Everything is served from the jar: the page's CSP
// allows no other origin.
import fs from 'node:fs';
import path from 'node:path';

const modules = path.resolve(process.argv[2] || 'node_modules');
const wa = path.join(modules, '@awesome.me/webawesome/dist-cdn');
const fa = path.join(modules, '@fortawesome/fontawesome-free/svgs');
const root = path.resolve(path.dirname(new URL(import.meta.url).pathname), '..', 'src/main/resources/ui');
const out = path.join(root, 'wa');
const iconsOut = path.join(root, 'icons');
const fontsOut = path.join(root, 'fonts');

export const COMPONENTS = [
  'button', 'checkbox', 'code-highlighter', 'copy-button', 'details', 'dialog', 'dropdown', 'dropdown-item', 'icon',
  'input', 'option', 'select', 'spinner', 'switch', 'tag-input', 'textarea',
];
const GRAMMARS = ['sql', 'bash', 'json'];
// Icons the page names, from Font Awesome Free (solid).
const ICONS = [
  'arrow-left', 'bolt', 'clock', 'database', 'ellipsis-vertical', 'gear', 'magnifying-glass', 'plug', 'plus',
  'robot', 'shield-halved',
];
// Latin and Latin Extended, in the weights the style sheet uses.
const FONTS = { sans: [400, 500, 600], mono: [400, 600] };

fs.rmSync(out, { recursive: true, force: true });
fs.rmSync(iconsOut, { recursive: true, force: true });
fs.rmSync(fontsOut, { recursive: true, force: true });

const seen = new Set();
function copy(rel) {
  if (seen.has(rel)) return;
  seen.add(rel);
  const src = path.join(wa, rel);
  if (!fs.existsSync(src)) throw new Error('missing ' + rel);
  fs.mkdirSync(path.dirname(path.join(out, rel)), { recursive: true });
  fs.copyFileSync(src, path.join(out, rel));
  const text = fs.readFileSync(src, 'utf8');
  const re = rel.endsWith('.css') ? /@import\s+url\(['"]?([^'")]+)['"]?\)/g
    : /(?:import|export)\s*(?:[^'"]*?from\s*)?["'](\.{1,2}\/[^"']+)["']|import\(\s*["'](\.{1,2}\/[^"']+)["']\s*\)/g;
  for (const m of text.matchAll(re)) {
    const spec = m[1] || m[2];
    if (spec.includes('*')) continue; // a bundler's comment, not an import
    if (/^https?:/.test(spec)) throw new Error(rel + ' loads ' + spec);
    copy(path.posix.normalize(path.posix.join(path.posix.dirname(rel), spec)));
  }
}

copy('webawesome.js');
copy('styles/webawesome.css');
for (const c of COMPONENTS) copy(`components/${c}/${c}.js`);
for (const g of GRAMMARS) copy(`assets/grammars/${g}.js`);
fs.copyFileSync(path.join(wa, 'assets/grammars/LICENSE'), path.join(out, 'assets/grammars/LICENSE'));
fs.copyFileSync(path.join(wa, '../LICENSE.md'), path.join(out, 'LICENSE.md'));

// The system icons (chevrons, close, eye...) are built in as data: URLs, which the CSP's connect-src
// refuses; app.js points the system library at these files instead.
const system = fs.readdirSync(path.join(wa, 'chunks')).map(f => fs.readFileSync(path.join(wa, 'chunks', f), 'utf8'))
  .find(t => t.includes('Font Awesome Free') && /\n\s+"?check"?:\s*`/.test(t));
const systemNames = [...new Set([...system.matchAll(/\n\s+"?([a-z][a-z0-9-]+)"?:\s*`/g)].map(m => m[1]))];
fs.mkdirSync(path.join(iconsOut, 'system'), { recursive: true });
for (const n of systemNames) {
  const f = ['solid', 'regular'].map(s => path.join(fa, s, n + '.svg')).find(fs.existsSync);
  if (f) fs.copyFileSync(f, path.join(iconsOut, 'system', n + '.svg'));
}
for (const n of ICONS) fs.copyFileSync(path.join(fa, 'solid', n + '.svg'), path.join(iconsOut, n + '.svg'));
fs.copyFileSync(path.join(fa, '../LICENSE.txt'), path.join(iconsOut, 'LICENSE.txt'));

fs.mkdirSync(fontsOut, { recursive: true });
for (const [family, weights] of Object.entries(FONTS)) {
  const from = path.join(modules, '@fontsource/ibm-plex-' + family);
  for (const w of weights) {
    for (const range of ['latin', 'latin-ext']) {
      fs.copyFileSync(path.join(from, 'files', `ibm-plex-${family}-${range}-${w}-normal.woff2`),
        path.join(fontsOut, `${family}-${range}-${w}.woff2`));
    }
  }
  fs.copyFileSync(path.join(from, 'LICENSE'), path.join(fontsOut, `LICENSE-${family}.txt`));
}

const size = dir => fs.readdirSync(dir, { recursive: true }).map(f => path.join(dir, f))
  .filter(f => fs.statSync(f).isFile()).reduce((s, f) => s + fs.statSync(f).size, 0);
console.log(`wa: ${seen.size} files, ${Math.round(size(out) / 1024)} KB; icons: ${Math.round(size(iconsOut) / 1024)} KB; fonts: ${Math.round(size(fontsOut) / 1024)} KB`);
