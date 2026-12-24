'use strict';
// Shows an alert from the camera phone when the page is closed.
self.addEventListener('install', () => self.skipWaiting());
self.addEventListener('activate', e => e.waitUntil(self.clients.claim()));
self.addEventListener('push', e => {
  let d = {};
  try { d = e.data.json(); } catch (x) { }
  const o = { body: d.body || '', icon: '/icon-192.png', badge: '/icon-192.png', tag: 'perch-' + (d.id || 0), renotify: true, data: { t: d.t || 0 } };
  if (d.id) o.image = '/api/event.jpg?t=' + d.id;
  e.waitUntil(self.registration.showNotification(d.title || 'Perch', o));
});
self.addEventListener('notificationclick', e => {
  e.notification.close();
  const t = e.notification.data.t;
  e.waitUntil((async () => {
    for (const c of await self.clients.matchAll({ type: 'window' })) {
      if (t) c.postMessage({ at: t });
      if ('focus' in c) return c.focus();
    }
    return self.clients.openWindow(t ? '/?at=' + t : '/');
  })());
});
