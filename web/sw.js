// Only the public application shell is available offline. Never cache API responses or observations.
const cacheName = "campuscats-shell-v30";
const shell = ["/", "/app.js", "/ui.js", "/qrcode.js", "/campus-map.js", "/device.js", "/capture.js", "/review.js", "/album.js", "/surveys.js", "/agent.js", "/agent-settings.js", "/community.js", "/journal.js", "/style.css", "/journal.css",
  "/profile.js", "/profile.css", "/manifest.webmanifest", "/assets/field-cat.jpg", "/assets/icon-192.png", "/assets/icon-512.png"];
self.addEventListener("install", event => {
  event.waitUntil((async () => {
    const cache = await caches.open(cacheName);
    await cache.addAll(shell.map(path => new Request(path, {cache: "reload"})));
    await self.skipWaiting();
  })());
});
self.addEventListener("activate", event => {
  event.waitUntil(caches.keys().then(keys => Promise.all(keys.filter(key => key.startsWith("campuscats-shell-") && key !== cacheName).map(key => caches.delete(key)))).then(() => self.clients.claim()));
});
self.addEventListener("fetch", event => {
  const url = new URL(event.request.url);
  if (event.request.method !== "GET" || url.origin !== self.location.origin || url.search) return;
  if (!shell.includes(url.pathname) && !/^\/[a-z0-9_-]+\.(css|js)$/.test(url.pathname)) return;
  event.respondWith((async () => {
    const cache = await caches.open(cacheName);
    try {
      const response = await fetch(event.request, {cache: "no-cache"});
      if (response.ok && !response.redirected) await cache.put(event.request, response.clone());
      return response;
    } catch {
      return (await cache.match(event.request)) || Response.error();
    }
  })());
});
