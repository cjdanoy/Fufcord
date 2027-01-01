// Fufcord service worker: always try the network first so updates land, fall back to the saved copy offline.
const C = "fufcord-v10";
self.addEventListener("install", e => {
  self.skipWaiting();
  e.waitUntil(caches.open(C).then(c => c.addAll(["./", "manifest.json", "icon-192.png", "icon-512.png"])).catch(() => {}));
});
self.addEventListener("activate", e => e.waitUntil(Promise.all([
  self.clients.claim(),
  caches.keys().then(ks => Promise.all(ks.filter(k => k !== C).map(k => caches.delete(k))))
])));
self.addEventListener("fetch", e => {
  const u = new URL(e.request.url);
  if (e.request.method !== "GET" || u.origin !== location.origin) return;
  if (u.pathname.includes("/__screen/")) return;   // the Android app answers these itself (screen pictures and sound while sharing)
  if (u.pathname.endsWith("/version.json") || u.pathname.endsWith("/digest.json")) return; // always ask the network, never cache
  e.respondWith(
    fetch(e.request).then(r => {
      const copy = r.clone();
      caches.open(C).then(c => c.put(e.request, copy)).catch(() => {});
      return r;
    }).catch(() => caches.match(e.request).then(r => r || caches.match("./")))
  );
});
