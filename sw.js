var V = "pocketly-2.6.0";
var CORE = ["./", "index.html", "manifest.webmanifest", "firebase-config.js", "icon-192.png", "icon-512.png"];

self.addEventListener("install", function (e) {
  e.waitUntil(caches.open(V).then(function (c) { return c.addAll(CORE); }));
});

self.addEventListener("message", function (e) {
  if (e.data && e.data.type === "SKIP_WAITING") self.skipWaiting();
});

self.addEventListener("activate", function (e) {
  e.waitUntil(
    caches.keys().then(function (ks) {
      return Promise.all(ks.filter(function (k) { return k !== V; }).map(function (k) { return caches.delete(k); }));
    }).then(function () { return self.clients.claim(); })
  );
});

function store(req, res) {
  if (res && (res.ok || res.type === "opaque")) {
    var cp = res.clone();
    caches.open(V).then(function (c) { c.put(req, cp); });
  }
  return res;
}

self.addEventListener("fetch", function (e) {
  var r = e.request;
  if (r.method !== "GET") return;
  var u = new URL(r.url);
  if (u.origin === location.origin) {
    e.respondWith(
      fetch(r).then(function (res) { return store(r, res); }).catch(function () {
        return caches.match(r).then(function (m) { return m || caches.match("index.html"); });
      })
    );
  } else if (u.hostname === "www.gstatic.com" && u.pathname.indexOf("/firebasejs/") === 0) {
    e.respondWith(
      caches.match(r).then(function (m) { return m || fetch(r).then(function (res) { return store(r, res); }); })
    );
  }
});
