'use strict';

/* 应用壳 + 收藏离线缓存。
   - 壳：仅白名单静态资源，断网可打开界面。
   - 收藏：仅缓存页面明确写入的收藏缩略图/预览图（Cache API 由页面填充，
     上限在页面侧控制）；视频原文件/转码流永不缓存。
   - 其余一切请求（/api/、证书下载、播放链接页等）只走网络、永不写入缓存，
     避免令牌相关响应或一次性链接被 SW 留存。
   Service Worker 只在 HTTPS（或 localhost）下生效；HTTP 局域网访问时页面
   会给出降级提示并引导迁移 HTTPS。 */

var SHELL_CACHE = 'reelisle-shell-v3';
var FAVORITES_CACHE = 'reelisle-favorites-v1';
var SHELL = ['/', '/index.html', '/app.js', '/styles.css', '/manifest.webmanifest',
  '/icon.svg', '/icon-192.png', '/icon-512.png'];

self.addEventListener('install', function (event) {
  event.waitUntil(
    caches.open(SHELL_CACHE)
      .then(function (cache) { return cache.addAll(SHELL); })
      .then(function () { return self.skipWaiting(); })
  );
});

self.addEventListener('activate', function (event) {
  event.waitUntil(
    caches.keys().then(function (keys) {
      return Promise.all(keys.map(function (key) {
        return (key === SHELL_CACHE || key === FAVORITES_CACHE)
          ? null : caches.delete(key);
      }));
    }).then(function () { return self.clients.claim(); })
  );
});

function isFavoriteImage(url) {
  return /^\/api\/v1\/assets\/\d+\/(thumb|preview)$/.test(url.pathname);
}

self.addEventListener('fetch', function (event) {
  var url = new URL(event.request.url);
  if (event.request.method !== 'GET' || url.origin !== self.location.origin) return;

  if (isFavoriteImage(url)) {
    // 收藏图：缓存优先（离线可看），未缓存则走网络且不自动写入，
    // 避免普通浏览把缓存撑爆——写入只由页面缓存收藏时发生。
    event.respondWith(
      caches.open(FAVORITES_CACHE).then(function (cache) {
        return cache.match(event.request).then(function (cached) {
          return cached || fetch(event.request);
        });
      })
    );
    return;
  }

  // 壳白名单之外的一切（API、证书、播放页、未知路径）：纯网络，不缓存。
  if (SHELL.indexOf(url.pathname) < 0) return;

  if (event.request.mode === 'navigate') {
    event.respondWith(
      fetch(event.request).catch(function () {
        return caches.match('/index.html');
      })
    );
    return;
  }

  event.respondWith(
    caches.match(event.request).then(function (cached) {
      var network = fetch(event.request).then(function (response) {
        if (response && response.ok) {
          var copy = response.clone();
          caches.open(SHELL_CACHE).then(function (cache) { cache.put(event.request, copy); });
        }
        return response;
      }).catch(function () { return cached; });
      return cached || network;
    })
  );
});
