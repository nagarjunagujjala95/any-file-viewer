/* Any File Viewer: keeps the app available without internet, and receives files shared from other apps. */
const CACHE = 'afv-app-fef4ad4d';
const SHARED = 'afv-shared';
const ASSETS = ["./", "index.html", "manifest.webmanifest", "icon-192.png", "icon-512.png", "icon-maskable-512.png", "pdf.min.js", "pdf.worker.min.js", "xlsx.full.min.js", "jszip.min.js", "docx-preview.min.js", "marked.min.js", "pako.min.js", "UTIF.js"];

self.addEventListener('install', event => {
  event.waitUntil(caches.open(CACHE).then(c => c.addAll(ASSETS)).then(() => self.skipWaiting()));
});
self.addEventListener('activate', event => {
  event.waitUntil(caches.keys()
    .then(keys => Promise.all(keys.filter(k => k.startsWith('afv-app-') && k !== CACHE).map(k => caches.delete(k))))
    .then(() => self.clients.claim()));
});

async function receiveShare(request) {
  try {
    const form = await request.formData();
    const cache = await caches.open(SHARED);
    let n = 0;
    const keep = (blob, name) => cache.put('shared-file-' + Date.now() + '-' + (n++), new Response(blob, {
      headers: { 'Content-Type': blob.type || 'application/octet-stream', 'X-Name': encodeURIComponent(name) } }));
    for (const f of form.getAll('files')) if (f && typeof f !== 'string') await keep(f, f.name || 'Shared file');
    if (!n) {
      const words = ['title', 'text', 'url'].map(k => form.get(k)).filter(v => typeof v === 'string' && v).join('\n');
      if (words) await keep(new Blob([words], { type: 'text/plain' }), 'Shared text.txt');
    }
  } catch (e) { /* nothing usable was shared */ }
  return Response.redirect('./?shared=' + Date.now(), 303);
}

self.addEventListener('fetch', event => {
  const req = event.request;
  const url = new URL(req.url);
  if (url.origin !== self.location.origin) return;
  if (req.method === 'POST' && url.pathname.endsWith('/share')) { event.respondWith(receiveShare(req)); return; }
  if (req.method !== 'GET') return;
  event.respondWith((async () => {
    const cache = await caches.open(CACHE);
    const hit = await cache.match(req, { ignoreSearch: true });
    const fresh = fetch(req).then(res => { if (res.ok) cache.put(url.search ? url.pathname : req, res.clone()); return res; });
    if (hit) { fresh.catch(() => {}); return hit; }      // show the saved copy at once, refresh it in the background
    return fresh;
  })());
});
