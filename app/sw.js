// Madar Web service worker (8.6.82-beta / madar-web-v46):
// - network-first for navigation HTML (never trap users on a stale version)
// - network-only for version.json (instant update detection)
// - stale-while-revalidate for same-origin static shell & audio assets
// - cache-first for versioned immutable CDN libraries (Leaflet, Lucide, Tailwind)
const CACHE = 'madar-web-v46';
const CDN_CACHE = 'madar-cdn-v46';
const SHELL_URLS = ['./', './index.html', './manifest.webmanifest', './icon.svg'];
const VERSIONED_CDN_RE = /^https:\/\/(unpkg\.com\/leaflet@1\.9\.4\/|unpkg\.com\/lucide@0\.460\.0\/|cdn\.tailwindcss\.com\/3\.4\.17)/;

self.addEventListener('install', (e) => {
  self.skipWaiting();
  e.waitUntil(
    caches.open(CACHE).then((c) => c.addAll(SHELL_URLS).catch(() => {}))
  );
});

self.addEventListener('activate', (e) => {
  e.waitUntil(
    caches.keys()
      .then((ks) => Promise.all(
        ks.filter((k) => (k.startsWith('madar-web-') && k !== CACHE) || (k.startsWith('madar-cdn-') && k !== CDN_CACHE))
          .map((k) => caches.delete(k))
      ))
      .then(() => self.clients.claim())
  );
});

self.addEventListener('fetch', (e) => {
  const req = e.request;
  if (req.method !== 'GET') return;
  const url = new URL(req.url);

  // Never cache live API calls (Firestore, Identity Toolkit, Recovery Worker, Mapbox tiles/API)
  if (
    url.hostname.includes('googleapis.com') ||
    url.hostname.includes('firebaseio.com') ||
    url.hostname.includes('workers.dev') ||
    url.hostname.includes('api.mapbox.com')
  ) {
    return;
  }

  // Always check version.json live so updates are detected immediately
  if (url.pathname.endsWith('/version.json')) {
    e.respondWith(fetch(req, { cache: 'no-store' }));
    return;
  }

  // Network-first for HTML page navigations
  const isPage = req.mode === 'navigate' || url.pathname.endsWith('/app/') || url.pathname.endsWith('/app/index.html');
  if (isPage) {
    e.respondWith(
      fetch(req, { cache: 'no-cache' })
        .then((r) => {
          if (r && r.ok) {
            const copy = r.clone();
            caches.open(CACHE).then((c) => c.put('./index.html', copy));
          }
          return r;
        })
        .catch(() => caches.match('./index.html'))
    );
    return;
  }

  // Cache-first for pinned/versioned CDN assets
  if (VERSIONED_CDN_RE.test(req.url)) {
    e.respondWith(
      caches.open(CDN_CACHE).then((c) =>
        c.match(req).then((hit) => hit || fetch(req).then((r) => {
          if (r && r.ok) c.put(req, r.clone());
          return r;
        }))
      )
    );
    return;
  }

  // Stale-while-revalidate for same-origin static assets (icons, manifest, voice mp3, css/js)
  if (url.origin === location.origin) {
    e.respondWith(
      caches.open(CACHE).then((c) =>
        c.match(req).then((hit) => {
          const networkPromise = fetch(req).then((r) => {
            if (r && r.ok) c.put(req, r.clone());
            return r;
          }).catch(() => hit);
          return hit || networkPromise;
        })
      )
    );
  }
});
