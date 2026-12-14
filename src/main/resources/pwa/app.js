'use strict';

/* ReelIsle 手机 PWA：同源访问电脑上的局域网服务。
   令牌存 localStorage 并以 Bearer 头发送；<img>/<video>/EventSource 无法带头，
   依赖配对时服务端下发的 HttpOnly cookie（同源自动携带）。 */

var TOKEN_KEY = 'reelisle.token';
var COLOR_HEX = {
  red: '#E5484D', orange: '#F08A24', yellow: '#F2C94C', green: '#4CAF7D',
  blue: '#4A90D9', purple: '#9B6DD6', gray: '#8A9499'
};
var COLOR_NAMES = {
  red: '红', orange: '橙', yellow: '黄', green: '绿', blue: '蓝', purple: '紫', gray: '灰'
};
var DEVICE_KEY = 'reelisle.device';

var state = {
  token: localStorage.getItem(TOKEN_KEY) || '',
  device: null,
  canDelete: false,
  canBrowse: true,
  canUpload: false,
  summary: null,
  assets: [],
  listGeneration: 0,
  offset: 0,
  hasMore: false,
  loading: false,
  filter: { query: '', type: '', favorite: false, tag: '', rootId: null, smartFolderId: null, albumId: null, label: '' },
  detailIndex: -1,
  detailAsset: null,
  events: null,
  connected: false,
  lastAuthCheck: 0,
  refreshTimer: null,
  transcodeTimer: null,
  transcodePreset: 'balanced',
  transcodeJobId: null,
  serverInfo: null,
  secure: location.protocol === 'https:'
};
try { state.device = JSON.parse(localStorage.getItem(DEVICE_KEY) || 'null'); } catch (e) { state.device = null; }

function $(id) { return document.getElementById(id); }
function esc(s) {
  return String(s == null ? '' : s).replace(/[&<>"']/g, function (c) {
    return { '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c];
  });
}
var toastTimer = null;
function toast(msg) {
  var el = $('toast');
  el.textContent = msg;
  el.hidden = false;
  clearTimeout(toastTimer);
  toastTimer = setTimeout(function () { el.hidden = true; }, 2600);
}
function fmtDuration(ms) {
  if (!ms && ms !== 0) return '';
  var s = Math.round(ms / 1000);
  var m = Math.floor(s / 60);
  var h = Math.floor(m / 60);
  var ss = String(s % 60).padStart(2, '0');
  if (h > 0) return h + ':' + String(m % 60).padStart(2, '0') + ':' + ss;
  return m + ':' + ss;
}
function fmtSize(bytes) {
  if (!bytes && bytes !== 0) return '';
  var units = ['B', 'KB', 'MB', 'GB', 'TB'];
  var v = bytes, i = 0;
  while (v >= 1024 && i < units.length - 1) { v /= 1024; i++; }
  return (i === 0 ? v : v.toFixed(1)) + ' ' + units[i];
}
function fmtDate(ms) {
  if (!ms) return '';
  var d = new Date(ms);
  return d.getFullYear() + '-' + String(d.getMonth() + 1).padStart(2, '0') + '-' +
    String(d.getDate()).padStart(2, '0');
}

/* ---------------- API ---------------- */

function api(path, options) {
  options = options || {};
  var headers = { 'Accept': 'application/json' };
  if (state.token) headers['Authorization'] = 'Bearer ' + state.token;
  var init = { method: options.method || 'GET', headers: headers, credentials: 'same-origin' };
  var controller = ('AbortController' in window) ? new AbortController() : null;
  var timer = null;
  if (controller) {
    init.signal = controller.signal;
    timer = setTimeout(function () { controller.abort(); }, options.timeoutMs || 20000);
  }
  if (options.body !== undefined) {
    headers['Content-Type'] = 'application/json';
    init.body = JSON.stringify(options.body);
  }
  return fetch(path, init).then(function (resp) {
    if (timer) clearTimeout(timer);
    return resp.json().catch(function () { return null; }).then(function (json) {
      if (resp.status === 401 && path !== '/api/v1/pair') {
        onUnauthorized();
      }
      if (!resp.ok) {
        var message = (json && json.error && json.error.message) || ('请求失败（' + resp.status + '）');
        var err = new Error(message);
        err.status = resp.status;
        throw err;
      }
      setConnected(true);
      return json ? json.data : null;
    });
  }, function (networkErr) {
    if (timer) clearTimeout(timer);
    setConnected(false);
    if (networkErr && networkErr.name === 'AbortError') {
      var err = new Error('连接超时，请确认同一 Wi-Fi 后重试');
      err.status = 0;
      throw err;
    }
    throw networkErr;
  });
}

function clearLocalPairingData() {
  // Revoked/disconnected: offline favourites, cached images and upload
  // resume records belong to the old pairing and must not linger.
  try { localStorage.removeItem(FAVORITES_SNAPSHOT_KEY); } catch (e) { /* ignore */ }
  try { localStorage.removeItem(UPLOAD_RESUME_KEY); } catch (e) { /* ignore */ }
  if ('caches' in window) {
    caches.delete(FAVORITES_CACHE).catch(function () { /* ignore */ });
  }
  state.assets = [];
  state.summary = null;
}

function onUnauthorized() {
  state.token = '';
  state.device = null;
  localStorage.removeItem(TOKEN_KEY);
  localStorage.removeItem(DEVICE_KEY);
  clearLocalPairingData();
  stopEvents();
  showPair('配对已失效，请重新扫码或输入配对码。');
}

function setConnected(ok) {
  state.connected = ok;
  $('connState').classList.toggle('offline', !ok);
  $('connText').textContent = ok ? '已连接' : '未连接';
  $('offlineBanner').hidden = ok || !state.token;
  $('meConn').textContent = ok ? '已连接' : '无法连接电脑';
}

/* ---------------- Pairing ---------------- */

function defaultDeviceName() {
  var ua = navigator.userAgent || '';
  if (/iPhone/.test(ua)) return 'iPhone';
  if (/iPad/.test(ua)) return 'iPad';
  if (/Android/.test(ua)) return 'Android 手机';
  return '手机';
}

function showPair(errorMessage) {
  $('appView').hidden = true;
  $('detailView').hidden = true;
  $('pairView').hidden = false;
  if (!$('pairName').value) $('pairName').value = defaultDeviceName();
  var err = $('pairError');
  if (errorMessage) { err.textContent = errorMessage; err.hidden = false; }
  else err.hidden = true;
}

function doPair(code) {
  var name = $('pairName').value.trim() || defaultDeviceName();
  $('pairButton').disabled = true;
  $('pairError').hidden = true;
  return api('/api/v1/pair', { method: 'POST', body: { code: code, deviceName: name } })
    .then(function (data) {
      state.token = data.token;
      state.device = data.device;
      localStorage.setItem(TOKEN_KEY, state.token);
      localStorage.setItem(DEVICE_KEY, JSON.stringify(state.device));
      // 配对码不要留在地址栏 / 历史里。
      if (location.search) history.replaceState(null, '', location.pathname);
      toast('配对成功');
      enterApp();
    })
    .catch(function (err) {
      if (location.search) history.replaceState(null, '', location.pathname);
      showPair(err && err.status === 401 ? '配对码无效或已过期，请在电脑上重新生成。'
        : '无法连接电脑，请确认在同一局域网内。');
    })
    .then(function () { $('pairButton').disabled = false; });
}

/* ---------------- HTTPS migration / certificate ---------------- */

function isHttpLan() {
  return location.protocol === 'http:' &&
    location.hostname !== 'localhost' && location.hostname !== '127.0.0.1';
}

function loadServerInfo() {
  return fetch('/api/v1/server-info', { credentials: 'same-origin' })
    .then(function (r) { return r.json(); })
    .then(function (json) {
      state.serverInfo = json && json.data;
      updateHttpsUi();
      return state.serverInfo;
    }).catch(function () { return null; });
}

function updateHttpsUi() {
  var info = state.serverInfo;
  var show = isHttpLan() && info && info.httpsUrl;
  $('httpsBanner').hidden = !show;
  var pairBox = $('pairHttpsBox');
  if (pairBox) {
    pairBox.hidden = !show;
    if (show) {
      $('pairHttpsText').textContent =
        '建议改用 HTTPS 入口 ' + info.httpsUrl +
        '（可安装为应用、收藏可离线看）。首次需先安装并信任电脑的自签证书，' +
        '指纹 ' + (info.certFingerprint || '') + '，请与电脑「局域网」页核对一致。' +
        'iPhone 安装描述文件后还需在「设置 > 通用 > 关于本机 > 证书信任设置」开启完全信任。';
    }
  }
}

function migrateToHttps() {
  var info = state.serverInfo;
  if (!info || !info.httpsUrl) { toast('未获取到 HTTPS 地址'); return; }
  if (!state.token) { location.href = info.httpsUrl + '/'; return; }
  api('/api/v1/migration-ticket', { method: 'POST' }).then(function (data) {
    location.href = data.httpsUrl || (info.httpsUrl + '/?ticket=' + encodeURIComponent(data.ticket));
  }).catch(function () {
    toast('迁移票据获取失败，请扫电脑上的新二维码重新配对');
  });
}

function doTicketPair(ticket) {
  return api('/api/v1/pair', { method: 'POST', body: { ticket: ticket } })
    .then(function (data) {
      state.token = data.token;
      state.device = data.device;
      localStorage.setItem(TOKEN_KEY, state.token);
      localStorage.setItem(DEVICE_KEY, JSON.stringify(state.device));
      history.replaceState(null, '', location.pathname);
      toast('已迁移到 HTTPS，设备与权限保持不变');
      enterApp();
    })
    .catch(function () {
      history.replaceState(null, '', location.pathname);
      showPair('迁移票据无效或已过期，请扫电脑上的二维码重新配对。');
    });
}

/* ---------------- App entry / summary ---------------- */

function enterApp() {
  $('pairView').hidden = true;
  $('appView').hidden = false;
  loadSummary();
  reloadAssets();
  loadFolders();
  loadTags();
  startEvents();
}

function loadSummary() {
  return api('/api/v1/library/summary').then(function (data) {
    state.summary = data;
    state.canDelete = !!data.canDelete;
    state.canBrowse = data.canBrowse !== false;
    state.canUpload = !!data.canUpload;
    if (data.httpsUrl) {
      state.serverInfo = {
        httpsUrl: data.httpsUrl, httpUrl: data.httpUrl,
        certFingerprint: data.certFingerprint
      };
      updateHttpsUi();
    }
    if (data.device) {
      state.device = data.device;
      localStorage.setItem(DEVICE_KEY, JSON.stringify(state.device));
    }
    $('meDeviceName').textContent = state.device ? state.device.name : '—';
    $('meTotal').textContent = data.total;
    $('meFavorites').textContent = data.favoriteCount;
    $('meCanDelete').textContent = state.canDelete ? '已开启' : '未开启（电脑端设置）';
    $('meCanBrowse').textContent = state.canBrowse ? '已开启' : '已被电脑关闭';
    $('meCanUpload').textContent = state.canUpload ? '已开启' : '未开启（电脑端设置）';
    if (!state.canBrowse) toast('这台设备的浏览权限已被电脑关闭');
    updateUploadHint(data);
    if (state.detailAsset) $('detailDelete').hidden = !state.canDelete;
  }).catch(function () { /* 断线提示由 setConnected 处理 */ });
}

/* ---------------- Browse ---------------- */

function assetsUrl(offset, limit) {
  var f = state.filter;
  var params = new URLSearchParams();
  params.set('limit', String(limit));
  params.set('offset', String(offset));
  if (f.query) params.set('query', f.query);
  if (f.type) params.set('type', f.type);
  if (f.favorite) params.set('favorite', 'true');
  if (f.tag) params.set('tag', f.tag);
  if (f.rootId != null) params.set('rootId', String(f.rootId));
  if (f.smartFolderId != null) params.set('smartFolderId', String(f.smartFolderId));
  if (f.albumId != null) params.set('albumId', String(f.albumId));
  return '/api/v1/assets?' + params.toString();
}

function reloadAssets() {
  state.listGeneration++;
  state.loading = false;
  state.assets = [];
  state.offset = 0;
  state.hasMore = true;
  renderGrid();
  return loadMore();
}

function loadMore() {
  if (state.loading || !state.hasMore || !state.token) return Promise.resolve();
  var generation = state.listGeneration;
  state.loading = true;
  $('gridLoading').hidden = false;
  $('gridError').hidden = true;
  if (!state.assets.length) {
    $('gridSkeleton').innerHTML = new Array(12).join('<div class="skeleton-tile"></div>') +
      '<div class="skeleton-tile"></div>';
    $('gridSkeleton').hidden = false;
  }
  return api(assetsUrl(state.offset, 90)).then(function (data) {
    if (generation !== state.listGeneration) return; // stale page: filter changed
    state.assets = state.assets.concat(data.items || []);
    state.offset = data.nextOffset != null ? data.nextOffset : state.assets.length;
    state.hasMore = !!data.hasMore;
    if (state.filter.favorite) {
      // Merge, never shrink: browsing one page must not overwrite a larger
      // offline snapshot taken by cacheFavorites().
      mergeFavoritesSnapshot(state.assets);
    }
    renderGrid();
  }).catch(function (err) {
    if (generation !== state.listGeneration) return;
    if (err && err.status === 403) {
      state.hasMore = false;
      $('gridEmpty').hidden = true;
      $('gridErrorText').textContent = '这台设备的浏览权限已被电脑关闭。在电脑 ReelIsle 的局域网设置里重新开启后点重试。';
      $('gridError').hidden = false;
      return;
    }
    // Offline: favorites fall back to the local snapshot + SW image cache.
    if (state.filter.favorite && !state.assets.length) {
      var snapshot = loadFavoritesSnapshot();
      if (snapshot && snapshot.items.length) {
        state.assets = snapshot.items;
        state.hasMore = false;
        renderGrid();
        toast('离线：正在显示已缓存的收藏');
        return;
      }
    }
    if (!state.assets.length) {
      $('gridEmpty').hidden = true;
      $('gridErrorText').textContent = '无法连接电脑。请确认同一 Wi-Fi 且电脑上的 ReelIsle 正在运行，恢复后点重试。';
      $('gridError').hidden = false;
    }
  }).then(function () {
    if (generation === state.listGeneration) {
      state.loading = false;
      $('gridLoading').hidden = true;
      $('gridSkeleton').hidden = true;
    }
  });
}

function renderGrid() {
  var grid = $('grid');
  var html = state.assets.map(function (a, i) {
    var badge = a.mediaType === 'video'
      ? '<span class="badge">▶ ' + esc(fmtDuration(a.durationMs)) + '</span>' : '';
    var fav = a.favorite ? '<span class="fav-badge">♥</span>' : '';
    var colorBadge = a.colorLabel
      ? '<span class="color-badge" style="background:' + (COLOR_HEX[a.colorLabel] || '#888') + '"></span>' : '';
    var ratingBadge = a.rating > 0
      ? '<span class="rating-badge">★' + a.rating + '</span>' : '';
    return '<button type="button" class="tile" data-index="' + i + '" aria-label="' + esc(a.fileName) + '">' +
      '<img loading="lazy" src="/api/v1/assets/' + a.id + '/thumb?size=256&v=' +
      (a.mtimeMs || 0) + '" alt="">' +
      fav + colorBadge + ratingBadge + badge + '</button>';
  }).join('');
  grid.innerHTML = html;
  $('gridEmpty').hidden = state.assets.length > 0;
  if (!state.assets.length) $('gridEmpty').textContent = '没有符合条件的素材。试试清除筛选或换个关键词。';
  updateFilterBanner();
}

function updateFilterBanner() {
  var f = state.filter;
  var label = f.label || (f.tag ? '标签：' + f.tag : '');
  $('filterBanner').hidden = !label;
  $('filterBannerText').textContent = label;
}

function setFilter(patch, label) {
  state.filter = { query: state.filter.query, type: '', favorite: false, tag: '', rootId: null, smartFolderId: null, albumId: null, label: label || '' };
  Object.assign(state.filter, patch);
  syncTypeChips();
  switchTab('home');
  reloadAssets();
}

function syncTypeChips() {
  var chips = $('typeChips').querySelectorAll('.chip');
  chips.forEach(function (chip) {
    var active = chip.dataset.favorite
      ? state.filter.favorite
      : (!state.filter.favorite && (chip.dataset.type || '') === state.filter.type);
    chip.classList.toggle('active', active);
  });
}

/* ---------------- Folders / tags ---------------- */

function loadFolders() {
  return api('/api/v1/folders').then(function (data) {
    var roots = data.roots || data.items || [];
    $('folderList').innerHTML = roots.map(function (r) {
      var offline = r.status && r.status !== 'online'
        ? '<span class="offline-tag">' + esc(r.status) + '</span>' : '';
      return '<li><button type="button" data-root="' + r.id + '" data-name="' + esc(r.displayName) + '">' +
        '<span>' + esc(r.displayName) + offline + '</span>' +
        '<span class="count">' + (r.assetCount || 0) + '</span></button></li>';
    }).join('');
    $('foldersEmpty').hidden = roots.length > 0;
    return api('/api/v1/albums').then(function (albumData) {
      var albums = (albumData && (albumData.items || albumData.albums)) || [];
      $('albumList').innerHTML = albums.map(function (a) {
        return '<li><button type="button" data-album="' + a.id + '" data-name="' + esc(a.name) + '">' +
          '<span>' + esc(a.name) + '</span><span class="count">' + (a.assetCount || 0) + '</span></button></li>';
      }).join('') || '<li><button type="button" disabled><span>暂无相册，在电脑上创建</span></button></li>';
      return api('/api/v1/smart-folders');
    });
  }).then(function (data) {
    var folders = (data && (data.items || data.smartFolders)) || [];
    $('smartList').innerHTML = folders.map(function (s) {
      return '<li><button type="button" data-smart="' + s.id + '" data-name="' + esc(s.name) + '">' +
        '<span>' + esc(s.name) + '</span><span class="count">›</span></button></li>';
    }).join('') || '<li><button type="button" disabled><span>暂无智能文件夹</span></button></li>';
  }).catch(function () { /* ignore */ });
}

function loadTags() {
  return api('/api/v1/tags').then(function (data) {
    var tags = data.items || data.tags || [];
    $('tagCloud').innerHTML = tags.map(function (t) {
      return '<button type="button" class="tag-chip" data-tag="' + esc(t.name) + '">' +
        esc(t.name) + '<span class="count">' + (t.count || 0) + '</span></button>';
    }).join('');
    $('tagsEmpty').hidden = tags.length > 0;
  }).catch(function () { /* ignore */ });
}

/* ---------------- Detail ---------------- */

function openDetail(index) {
  if (index < 0 || index >= state.assets.length) return;
  state.detailIndex = index;
  var asset = state.assets[index];
  state.detailAsset = asset;
  $('detailView').hidden = false;
  document.body.style.overflow = 'hidden';
  renderDetail(asset);
  api('/api/v1/assets/' + asset.id).then(function (data) {
    if (state.detailAsset && state.detailAsset.id === data.id) {
      state.detailAsset = data;
      state.assets[state.detailIndex] = data;
      renderDetail(data, true);
    }
  }).catch(function () { /* 列表数据已足够展示 */ });
}

function closeDetail() {
  stopTranscodePolling();
  var video = $('detailMedia').querySelector('video');
  if (video) { video.pause(); video.removeAttribute('src'); video.load(); }
  $('detailMedia').innerHTML = '';
  $('detailView').hidden = true;
  document.body.style.overflow = '';
  state.detailAsset = null;
  state.detailIndex = -1;
}

function renderDetail(asset, keepMedia) {
  $('detailName').textContent = asset.fileName;
  var favBtn = $('detailFavorite');
  favBtn.textContent = asset.favorite ? '♥' : '♡';
  favBtn.classList.toggle('on', !!asset.favorite);
  $('detailDelete').hidden = !state.canDelete;
  $('detailPrev').disabled = state.detailIndex <= 0;
  $('detailNext').disabled = state.detailIndex >= state.assets.length - 1 && !state.hasMore;

  if (!keepMedia) {
    stopTranscodePolling();
    var media = $('detailMedia');
    if (asset.mediaType === 'video') {
      media.innerHTML = '<video controls playsinline preload="metadata" ' +
        'poster="/api/v1/assets/' + asset.id + '/thumb?size=512&v=' + (asset.mtimeMs || 0) + '" ' +
        'src="/api/v1/assets/' + asset.id + '/stream"></video>';
      $('transcodeBar').hidden = false;
      $('transcodeText').textContent = '若无法播放，可由电脑转码后播放。';
      $('transcodeButton').disabled = false;
      $('transcodeButton').textContent = '转码播放';
      var video = media.querySelector('video');
      video.addEventListener('error', function () {
        $('transcodeText').textContent = '此视频编码无法直接播放，可由电脑转码。';
      }, true);
    } else {
      media.innerHTML = '<img src="/api/v1/assets/' + asset.id + '/preview?v=' +
        (asset.mtimeMs || 0) + '" alt="' + esc(asset.fileName) + '">';
      $('transcodeBar').hidden = true;
    }
  }

  var lines = [];
  if (asset.width && asset.height) lines.push(asset.width + ' × ' + asset.height);
  if (asset.durationMs) lines.push('时长 ' + fmtDuration(asset.durationMs));
  lines.push(fmtSize(asset.sizeBytes));
  if (asset.mtimeMs) lines.push(fmtDate(asset.mtimeMs));
  var meta = asset.meta;
  if (meta) {
    if (meta.cameraMake || meta.cameraModel) lines.push([meta.cameraMake, meta.cameraModel].filter(Boolean).join(' '));
    if (meta.takenAtMs) lines.push('拍摄 ' + fmtDate(meta.takenAtMs));
    if (meta.videoCodec) lines.push('视频编码 ' + meta.videoCodec);
    if (meta.audioCodec) lines.push('音频编码 ' + meta.audioCodec);
  }
  if (asset.relPath) lines.push(asset.relPath);
  $('detailMeta').textContent = lines.filter(Boolean).join(' · ');

  $('detailCaptionText').textContent = asset.caption || '暂无说明';
  $('captionInput').value = asset.caption || '';
  $('detailAlbums').textContent = asset.albums && asset.albums.length
    ? '所在相册：' + asset.albums.join('、') : '';
  renderRatingColors(asset);
  if (!keepMedia) $('castPanel').innerHTML = '';

  var tags = asset.tags || [];
  $('detailTags').innerHTML = tags.length ? tags.map(function (t) {
    return '<span class="tag-chip">' + esc(t) +
      '<button type="button" class="remove" data-remove-tag="' + esc(t) + '" aria-label="移除标签">×</button></span>';
  }).join('') : '<span class="hint">暂无标签</span>';
}

function updateDetailAsset(updated) {
  if (!updated) return;
  state.detailAsset = updated;
  if (state.detailIndex >= 0) state.assets[state.detailIndex] = updated;
  renderDetail(updated, true);
  renderGrid();
}

function toggleFavorite() {
  var asset = state.detailAsset;
  if (!asset) return;
  api('/api/v1/assets/' + asset.id + '/favorite', {
    method: 'PUT', body: { favorite: !asset.favorite }
  }).then(function (updated) {
    if (updated && !updated.favorite) removeFromFavoritesSnapshot(updated.id);
    updateDetailAsset(updated);
  }).catch(function (err) { toast(err.message || '操作失败'); });
}

function renderRatingColors(asset) {
  var rating = asset.rating || 0;
  $('detailRating').innerHTML = [1, 2, 3, 4, 5].map(function (n) {
    return '<button type="button" data-rating="' + n + '" class="' +
      (n <= rating ? 'on' : '') + '" aria-label="' + n + ' 星">' +
      (n <= rating ? '★' : '☆') + '</button>';
  }).join('') + (rating > 0
    ? '<button type="button" data-rating="0" class="color-clear">清除</button>' : '');
  $('detailColors').innerHTML = Object.keys(COLOR_HEX).map(function (name) {
    return '<button type="button" data-color="' + name + '" title="' + COLOR_NAMES[name] +
      '" aria-label="' + COLOR_NAMES[name] + '色标记" class="color-dot' +
      (asset.colorLabel === name ? ' on' : '') +
      '" style="background:' + COLOR_HEX[name] + '"></button>';
  }).join('') + (asset.colorLabel
    ? '<button type="button" data-color="" class="color-clear">清除颜色</button>' : '');
}

function setRating(rating) {
  var asset = state.detailAsset;
  if (!asset) return;
  api('/api/v1/assets/' + asset.id + '/rating', {
    method: 'PUT', body: { rating: rating }
  }).then(updateDetailAsset).catch(function (err) { toast(err.message || '评分失败'); });
}

function setColor(color) {
  var asset = state.detailAsset;
  if (!asset) return;
  api('/api/v1/assets/' + asset.id + '/color', {
    method: 'PUT', body: { colorLabel: color || null }
  }).then(updateDetailAsset).catch(function (err) { toast(err.message || '颜色标记失败'); });
}

function changeTags(add, remove) {
  var asset = state.detailAsset;
  if (!asset) return;
  api('/api/v1/assets/' + asset.id + '/tags', {
    method: 'PUT', body: { add: add, remove: remove }
  }).then(function (updated) {
    updateDetailAsset(updated);
    loadTags();
  }).catch(function (err) { toast(err.message || '操作失败'); });
}

function saveCaption() {
  var asset = state.detailAsset;
  if (!asset) return;
  var value = $('captionInput').value.trim();
  api('/api/v1/assets/' + asset.id + '/caption', {
    method: 'PUT', body: { caption: value || null }
  }).then(function (updated) {
    updateDetailAsset(updated);
    toast(value ? '说明已保存，可搜索' : '说明已清除');
  }).catch(function (err) { toast(err.message || '保存说明失败'); });
}

function deleteCurrent() {
  var asset = state.detailAsset;
  if (!asset || !state.canDelete) return;
  if (!confirm('将「' + asset.fileName + '」移入电脑回收站？可在电脑上撤销。')) return;
  api('/api/v1/assets/' + asset.id, { method: 'DELETE' }).then(function () {
    state.assets.splice(state.detailIndex, 1);
    toast('已移入电脑回收站，可在电脑上撤销');
    closeDetail();
    renderGrid();
    loadSummary();
  }).catch(function (err) {
    toast(err.status === 403 ? '该设备未开启删除权限' : (err.message || '删除失败'));
    if (err.status === 403) { state.canDelete = false; $('detailDelete').hidden = true; }
  });
}

/* ---------------- Transcode ---------------- */

function stopTranscodePolling() {
  if (state.transcodeTimer) { clearInterval(state.transcodeTimer); state.transcodeTimer = null; }
}

function startTranscode() {
  var asset = state.detailAsset;
  if (!asset) return;
  stopTranscodePolling();
  $('transcodeButton').disabled = true;
  $('transcodeText').textContent = '正在请求电脑转码…';
  api('/api/v1/assets/' + asset.id + '/transcode', {
    method: 'POST', body: { preset: state.transcodePreset }
  }).then(function (job) {
    pollTranscode(asset.id, job);
  }).catch(function (err) {
    $('transcodeButton').disabled = false;
    $('transcodeText').textContent = err.message || '转码请求失败';
  });
}

function transcodeControl(action) {
  if (!state.transcodeJobId || !state.detailAsset) return;
  var assetId = state.detailAsset.id;
  api('/api/v1/transcode/' + encodeURIComponent(state.transcodeJobId) + '/' + action,
    { method: 'POST' })
    .then(function (job) { pollTranscode(assetId, job); })
    .catch(function (err) { toast(err.message || '操作失败'); });
}

function pollTranscode(assetId, job) {
  state.transcodeJobId = job.jobId;
  function apply(j) {
    if (!state.detailAsset || state.detailAsset.id !== assetId) { stopTranscodePolling(); return; }
    state.transcodeJobId = j.jobId;
    var pct = Math.round((j.progress || 0) * 100);
    $('transcodeProgressWrap').hidden = !(j.status === 'running' || j.status === 'queued');
    $('transcodeProgress').style.width = pct + '%';
    $('transcodeActions').hidden = false;
    $('transcodePause').hidden = !(j.status === 'running' || j.status === 'queued');
    $('transcodePause').textContent = '暂停';
    $('transcodeCancel').hidden = !(j.status === 'running' || j.status === 'queued' ||
      j.status === 'paused');
    $('transcodeRetry').hidden = !(j.status === 'failed' || j.status === 'cancelled' ||
      j.status === 'paused');
    $('transcodeRetry').textContent = j.status === 'paused' ? '继续转码' : '重试';
    if (j.status === 'done') {
      stopTranscodePolling();
      $('transcodeProgressWrap').hidden = true;
      $('transcodeActions').hidden = true;
      $('transcodeText').textContent =
        '转码完成（' + (j.presetLabel || '') + '），正在播放转码版本。';
      $('transcodeButton').disabled = false;
      var video = $('detailMedia').querySelector('video');
      if (video) {
        video.src = j.streamUrl ||
          ('/api/v1/assets/' + assetId + '/stream?transcoded=1&preset=' + j.preset);
        video.play().catch(function () { /* 等待用户点击播放 */ });
      }
    } else if (j.status === 'failed') {
      stopTranscodePolling();
      $('transcodeButton').disabled = false;
      $('transcodeText').textContent = '转码失败' + (j.error ? '：' + j.error : '');
    } else if (j.status === 'cancelled') {
      stopTranscodePolling();
      $('transcodeButton').disabled = false;
      $('transcodeText').textContent = '转码已取消。';
    } else if (j.status === 'paused') {
      stopTranscodePolling();
      $('transcodeButton').disabled = false;
      $('transcodeText').textContent = '转码已暂停，继续时将从头转。';
    } else if (j.status === 'queued') {
      $('transcodeText').textContent = '排队转码中' +
        (j.queuePosition ? '（第 ' + j.queuePosition + ' 个）' : '') + '…';
    } else {
      $('transcodeText').textContent = '转码中 ' + pct + '%（' +
        (j.presetLabel || '') + '）…';
    }
  }
  apply(job);
  if (['done', 'failed', 'cancelled', 'paused'].indexOf(job.status) >= 0) return;
  stopTranscodePolling();
  state.transcodeTimer = setInterval(function () {
    api('/api/v1/transcode/' + encodeURIComponent(job.jobId)).then(apply).catch(function () {
      stopTranscodePolling();
      $('transcodeButton').disabled = false;
      $('transcodeText').textContent = '转码状态查询失败，请重试。';
    });
  }, 1500);
}

/* ---------------- Upload (chunked, resumable) ---------------- */

var UPLOAD_RESUME_KEY = 'reelisle.uploads';
var uploadItems = [];

function updateUploadHint(summary) {
  var el = $('uploadHint');
  if (!el) return;
  var label = summary && summary.uploadInboxLabel;
  var maxMb = summary && summary.maxUploadBytes
    ? Math.round(summary.maxUploadBytes / 1048576) : 2048;
  el.textContent = state.canUpload
    ? '将保存到电脑「' + (label || 'Inbox') + '」并自动索引。单文件上限 ' + maxMb + ' MB。'
    : '这台设备未开启上传权限。请在电脑「局域网」页的设备卡里为这台设备打开「上传到电脑」。';
}

function resumeMap() {
  try { return JSON.parse(localStorage.getItem(UPLOAD_RESUME_KEY) || '{}'); }
  catch (e) { return {}; }
}
function saveResumeMap(map) {
  try { localStorage.setItem(UPLOAD_RESUME_KEY, JSON.stringify(map)); } catch (e) { /* ignore */ }
}
function resumeKey(file) { return file.name + '|' + file.size + '|' + file.lastModified; }

function renderUploads() {
  $('uploadList').innerHTML = uploadItems.map(function (item, i) {
    var pct = Math.round((item.progress || 0) * 100);
    var actions = '';
    if (item.status === 'failed') {
      actions = '<div class="upload-actions">' +
        '<button type="button" data-upload-retry="' + i + '">重试（断点续传）</button>' +
        '<button type="button" data-upload-remove="' + i + '">移除</button></div>';
    } else if (item.status === 'done') {
      actions = '<div class="upload-actions">' +
        '<button type="button" data-upload-remove="' + i + '">移除</button></div>';
    }
    return '<div class="upload-item">' +
      '<div class="upload-name">' + esc(item.file.name) + '</div>' +
      '<div class="upload-meta">' + esc(item.message || '') + '</div>' +
      '<div class="upload-bar"><div style="width:' + pct + '%"></div></div>' +
      actions + '</div>';
  }).join('');
}

/* SHA-256 via WebCrypto (HTTPS/localhost only). On plain-HTTP LAN origins
   crypto.subtle is unavailable; uploads then proceed without a declared
   hash and the desktop falls back to size + content sniffing. */
function sha256Hex(buffer) {
  if (!window.crypto || !crypto.subtle) return Promise.resolve(null);
  return crypto.subtle.digest('SHA-256', buffer).then(function (digest) {
    return Array.prototype.map.call(new Uint8Array(digest), function (b) {
      return b.toString(16).padStart(2, '0');
    }).join('');
  }).catch(function () { return null; });
}

function fileSha256(file) {
  // Whole-file digest binds resume to content. Very large files skip it to
  // avoid holding a second copy in memory; per-chunk hashes still apply.
  if (file.size > 256 * 1024 * 1024 || !file.arrayBuffer) return Promise.resolve(null);
  return Promise.resolve().then(function () { return file.arrayBuffer(); })
    .then(sha256Hex).catch(function () { return null; });
}

function putChunk(uploadId, index, blob, onProgress) {
  return new Promise(function (resolve, reject) {
    var xhr = new XMLHttpRequest();
    xhr.open('PUT', '/api/v1/uploads/' + encodeURIComponent(uploadId) + '/chunks/' + index);
    if (state.token) xhr.setRequestHeader('Authorization', 'Bearer ' + state.token);
    xhr.setRequestHeader('Content-Type', 'application/octet-stream');
    if (blob._sha256) xhr.setRequestHeader('X-Chunk-Sha256', blob._sha256);
    xhr.upload.onprogress = function (e) {
      if (e.lengthComputable) onProgress(e.loaded);
    };
    xhr.onload = function () {
      var json = null;
      try { json = JSON.parse(xhr.responseText); } catch (e) { /* ignore */ }
      if (xhr.status >= 200 && xhr.status < 300) resolve(json && json.data);
      else reject(new Error((json && json.error && json.error.message) ||
        ('分片上传失败（' + xhr.status + '）')));
    };
    xhr.onerror = function () { reject(new Error('网络中断')); };
    xhr.send(blob);
  });
}

function uploadOne(item) {
  var file = item.file;
  item.status = 'uploading';
  item.message = '准备上传…';
  renderUploads();
  var map = resumeMap();
  var key = resumeKey(file);
  var createSession = function (hash) {
    return api('/api/v1/uploads', {
      method: 'POST',
      body: { fileName: file.name, sizeBytes: file.size, sha256: hash || undefined }
    });
  };
  var sessionPromise = fileSha256(file).then(function (hash) {
    item.sha256 = hash;
    if (!map[key]) return createSession(hash);
    // Resume: ask the desktop which chunks it already has. The stored
    // session is only reused when its declared hash matches this file's
    // content — same name/size/mtime with different bytes starts fresh
    // (and the stale session is aborted server-side).
    return api('/api/v1/uploads/' + encodeURIComponent(map[key]))
      .catch(function () { return null; })
      .then(function (existing) {
        var reusable = existing && existing.sizeBytes === file.size &&
          (!hash || existing.sha256 === hash);
        if (reusable) return existing;
        var staleId = map[key];
        delete map[key];
        saveResumeMap(map);
        var abortStale = staleId
          ? api('/api/v1/uploads/' + encodeURIComponent(staleId), { method: 'DELETE' })
              .catch(function () { /* already gone */ })
          : Promise.resolve();
        return abortStale.then(function () { return createSession(hash); });
      });
  });
  return sessionPromise.then(function (session) {
    map[key] = session.uploadId;
    saveResumeMap(map);
    var received = {};
    (session.receivedChunks || []).forEach(function (i) { received[i] = true; });
    var doneBytes = 0;
    var chain = Promise.resolve();
    var sendChunk = function (index) {
      var start = index * session.chunkSize;
      var blob = file.slice(start, Math.min(file.size, start + session.chunkSize));
      var hashed = (blob.arrayBuffer
        ? Promise.resolve().then(function () { return blob.arrayBuffer(); }).then(sha256Hex)
        : Promise.resolve(null)).then(function (hex) {
        if (hex) blob._sha256 = hex;
      }).catch(function () { /* hash is best-effort */ });
      var attempt = function (tries) {
        return putChunk(session.uploadId, index, blob, function (loaded) {
          item.progress = Math.min(0.99, (doneBytes + loaded) / file.size);
          item.message = '上传中 ' + Math.round(item.progress * 100) + '% · ' +
            fmtSize(doneBytes + loaded) + ' / ' + fmtSize(file.size);
          renderUploads();
        }).catch(function (err) {
          if (tries < 3) {
            item.message = '分片重试中（' + (tries + 1) + '/3）…';
            renderUploads();
            return new Promise(function (r) { setTimeout(r, 800 * tries); })
              .then(function () { return attempt(tries + 1); });
          }
          throw err;
        });
      };
      return hashed.then(function () { return attempt(1); })
        .then(function () { doneBytes += blob.size; });
    };
    for (var i = 0; i < session.chunkCount; i++) {
      (function (index) {
        if (received[index]) {
          doneBytes += Math.min(session.chunkSize, file.size - index * session.chunkSize);
          item.progress = doneBytes / file.size;
          item.message = '断点续传：已跳过已传分片，继续上传…';
          renderUploads();
        } else {
          chain = chain.then(function () { return sendChunk(index); });
        }
      })(i);
    }
    return chain.then(function () {
      item.message = '正在保存到电脑并索引…';
      item.progress = 0.99;
      renderUploads();
      return api('/api/v1/uploads/' + encodeURIComponent(session.uploadId) + '/complete',
        { method: 'POST' });
    });
  }).then(function (result) {
    var m = resumeMap();
    delete m[key];
    saveResumeMap(m);
    item.status = 'done';
    item.progress = 1;
    item.message = '已保存到电脑「' + result.savedTo + '」并完成索引';
    renderUploads();
    toast('上传完成：' + result.fileName);
    loadSummary();
    scheduleRefresh('library.changed', {});
  }).catch(function (err) {
    item.status = 'failed';
    item.message = '上传失败：' + (err.message || '网络错误') +
      '。已传分片保留在电脑上，点重试可断点续传。';
    renderUploads();
  });
}

/* Uploads run strictly one at a time: parallel completes racing for the
   same target name (and saturating the LAN link) help nobody. */
var uploadQueue = Promise.resolve();
function enqueueUpload(item) {
  uploadQueue = uploadQueue
    .then(function () { return uploadOne(item); })
    .catch(function () { /* one failure must not stall the queue */ });
  return uploadQueue;
}

function queueUploads(files) {
  if (!state.canUpload) {
    toast('未开启上传权限，请先在电脑上为这台设备开启');
    switchTab('me');
    return;
  }
  Array.prototype.forEach.call(files, function (file) {
    var item = { file: file, status: 'queued', progress: 0, message: '排队中…' };
    uploadItems.push(item);
    renderUploads();
    enqueueUpload(item);
  });
}

/* Removing a failed upload also aborts its server session (DELETE), so
   partial chunks do not sit on the desktop until expiry. */
function discardUpload(item) {
  var map = resumeMap();
  var key = resumeKey(item.file);
  var uploadId = map[key];
  if (uploadId) {
    delete map[key];
    saveResumeMap(map);
    api('/api/v1/uploads/' + encodeURIComponent(uploadId), { method: 'DELETE' })
      .catch(function () { /* session may already be gone/expired */ });
  }
}

/* ---------------- Favorites offline cache ---------------- */

var FAVORITES_CACHE = 'reelisle-favorites-v1';
var FAVORITES_SNAPSHOT_KEY = 'reelisle.favorites.snapshot';
var FAVORITES_MAX_ITEMS = 200;

function swAvailable() {
  return 'serviceWorker' in navigator && 'caches' in window &&
    (location.protocol === 'https:' || location.hostname === 'localhost' ||
     location.hostname === '127.0.0.1');
}

function favoriteImageUrls(asset) {
  return [
    '/api/v1/assets/' + asset.id + '/thumb?size=256&v=' + (asset.mtimeMs || 0),
    '/api/v1/assets/' + asset.id + '/preview?max=1024&v=' + (asset.mtimeMs || 0)
  ];
}

function saveFavoritesSnapshot(items) {
  try {
    localStorage.setItem(FAVORITES_SNAPSHOT_KEY, JSON.stringify({
      savedAt: Date.now(), items: items.slice(0, FAVORITES_MAX_ITEMS)
    }));
  } catch (e) { /* quota: snapshot is best-effort */ }
}

/* Browsing favourites merges into the offline snapshot instead of replacing
   it: a 90-item first page must not shrink a 200-item cached snapshot.
   Only cacheFavorites() (authoritative full fetch) replaces it. */
function mergeFavoritesSnapshot(items) {
  var existing = loadFavoritesSnapshot();
  if (!existing || !existing.items.length) {
    saveFavoritesSnapshot(items);
    return;
  }
  var byId = {};
  existing.items.forEach(function (a) { byId[a.id] = a; });
  items.forEach(function (a) { byId[a.id] = a; });
  var merged = existing.items.map(function (a) { return byId[a.id]; });
  items.forEach(function (a) {
    if (!existing.items.some(function (e) { return e.id === a.id; })) merged.push(a);
  });
  saveFavoritesSnapshot(merged);
}

function removeFromFavoritesSnapshot(assetId) {
  var existing = loadFavoritesSnapshot();
  if (existing) {
    saveFavoritesSnapshot(existing.items.filter(function (a) { return a.id !== assetId; }));
  }
  // Also drop cached images so an unfavourited/deleted item does not
  // keep showing from the offline cache.
  if ('caches' in window) {
    caches.open(FAVORITES_CACHE).then(function (cache) {
      return cache.keys().then(function (keys) {
        keys.forEach(function (req) {
          if (new URL(req.url).pathname.indexOf('/assets/' + assetId + '/') >= 0) {
            cache.delete(req);
          }
        });
      });
    }).catch(function () { /* ignore */ });
  }
}

function loadFavoritesSnapshot() {
  try {
    var data = JSON.parse(localStorage.getItem(FAVORITES_SNAPSHOT_KEY) || 'null');
    return data && data.items ? data : null;
  } catch (e) { return null; }
}

function cacheFavorites() {
  if (!swAvailable()) {
    toast('离线缓存需要 HTTPS 入口，请先迁移到 HTTPS');
    updateOfflineCacheStatus();
    return Promise.resolve();
  }
  $('offlineCacheStatus').textContent = '正在缓存收藏…';
  return api('/api/v1/assets?favorite=true&limit=500&offset=0').then(function (data) {
    var items = (data.items || []).slice(0, FAVORITES_MAX_ITEMS);
    saveFavoritesSnapshot(items);
    return caches.open(FAVORITES_CACHE).then(function (cache) {
      var urls = [];
      items.forEach(function (a) { urls = urls.concat(favoriteImageUrls(a)); });
      // Cache one by one so a single failure doesn't abort the batch.
      var chain = Promise.resolve();
      var ok = 0;
      urls.forEach(function (url) {
        chain = chain.then(function () {
          return fetch(url, { credentials: 'same-origin' }).then(function (resp) {
            if (resp.ok) return cache.put(url, resp).then(function () { ok++; });
          }).catch(function () { /* skip */ });
        });
      });
      return chain.then(function () { return evictFavoritesCache(cache); })
        .then(function () {
          toast('已缓存 ' + items.length + ' 件收藏（' + ok + ' 张图）');
          updateOfflineCacheStatus();
        });
    });
  }).catch(function () {
    toast('缓存失败：无法连接电脑');
    updateOfflineCacheStatus();
  });
}

/* Cap: at most 2 entries per item * FAVORITES_MAX_ITEMS, oldest evicted first. */
function evictFavoritesCache(cache) {
  return cache.keys().then(function (keys) {
    var excess = keys.length - FAVORITES_MAX_ITEMS * 2;
    if (excess <= 0) return null;
    var chain = Promise.resolve();
    keys.slice(0, excess).forEach(function (req) {
      chain = chain.then(function () { return cache.delete(req); });
    });
    return chain;
  });
}

function clearFavoritesCache() {
  var done = function () {
    localStorage.removeItem(FAVORITES_SNAPSHOT_KEY);
    toast('收藏离线缓存已清理');
    updateOfflineCacheStatus();
  };
  if ('caches' in window) caches.delete(FAVORITES_CACHE).then(done, done);
  else done();
}

function updateOfflineCacheStatus() {
  var el = $('offlineCacheStatus');
  if (!el) return;
  if (!swAvailable()) {
    el.textContent = isHttpLan()
      ? '当前是 HTTP 访问，离线缓存不可用。迁移到 HTTPS 后可缓存收藏、离线查看。'
      : '当前浏览器不支持离线缓存（Service Worker）。';
    return;
  }
  var snapshot = loadFavoritesSnapshot();
  var base = snapshot
    ? '已缓存 ' + snapshot.items.length + ' 件收藏（' + fmtDate(snapshot.savedAt) + '）'
    : '尚未缓存收藏。';
  if (navigator.storage && navigator.storage.estimate) {
    navigator.storage.estimate().then(function (est) {
      el.textContent = base + ' 本机存储占用约 ' + fmtSize(est.usage || 0) +
        '，上限 ' + FAVORITES_MAX_ITEMS + ' 件收藏。';
    }).catch(function () { el.textContent = base; });
  } else {
    el.textContent = base;
  }
}

/* ---------------- Cast (DLNA + TV play link) ---------------- */

function castDiscover() {
  var asset = state.detailAsset;
  if (!asset) return;
  $('castPanel').innerHTML = '<p class="hint">正在发现 DLNA 电视…</p>';
  api('/api/v1/cast/devices?force=1').then(function (data) {
    var devices = data.items || [];
    if (!devices.length) {
      $('castPanel').innerHTML = '<p class="hint">未发现 DLNA 电视。确认电视与手机/电脑同一局域网且已开启 DLNA。' +
        '也可以生成播放链接二维码，用电视浏览器打开（非原生投屏）。</p>';
      return;
    }
    $('castPanel').innerHTML = devices.map(function (d) {
      return '<div class="upload-item"><div class="upload-name">' + esc(d.name) + '</div>' +
        '<div class="upload-meta">' + esc([d.manufacturer, d.model].filter(Boolean).join(' · ')) + '</div>' +
        '<div class="upload-actions">' +
        '<button type="button" data-cast-play="' + esc(d.id) + '">推送播放</button>' +
        '<button type="button" data-cast-stop="' + esc(d.id) + '">停止</button>' +
        '</div></div>';
    }).join('');
  }).catch(function (err) {
    $('castPanel').innerHTML = '<p class="hint">发现失败：' + esc(err.message || '') + '</p>';
  });
}

function castPlay(deviceId) {
  var asset = state.detailAsset;
  if (!asset) return;
  toast('正在推送到电视…');
  api('/api/v1/cast/play', {
    method: 'POST',
    body: { deviceId: deviceId, assetId: asset.id, preset: state.transcodePreset }
  }).then(function (result) {
    toast(result.message);
  }).catch(function (err) { toast(err.message || '推送失败'); });
}

function castStop(deviceId) {
  api('/api/v1/cast/stop', { method: 'POST', body: { deviceId: deviceId } })
    .then(function (result) { toast(result.message); })
    .catch(function (err) { toast(err.message || '停止失败'); });
}

function castLink() {
  var asset = state.detailAsset;
  if (!asset) return;
  api('/api/v1/cast/link', {
    method: 'POST', body: { assetId: asset.id, preset: state.transcodePreset }
  }).then(function (data) {
    $('castPanel').innerHTML =
      '<div class="upload-item" style="text-align:center">' +
      '<img src="' + esc(data.qrUrl) + '" alt="电视播放链接二维码" ' +
      'style="width:220px;height:220px;background:#fff;border-radius:12px;padding:8px">' +
      '<div class="upload-meta">' + esc(data.note) + '</div>' +
      '<div class="upload-meta" style="word-break:break-all">' + esc(data.url) + '</div>' +
      '</div>';
  }).catch(function (err) { toast(err.message || '生成链接失败'); });
}

/* ---------------- Realtime (SSE) ---------------- */

function startEvents() {
  stopEvents();
  if (!state.token || typeof EventSource === 'undefined') return;
  var source = new EventSource('/api/v1/events');
  state.events = source;
  source.onopen = function () { setConnected(true); };
  source.onerror = function () {
    setConnected(false);
    // EventSource 会自动重连；若是令牌被吊销，借 summary 检查确认并回到配对页。
    var now = Date.now();
    if (now - state.lastAuthCheck > 10000) {
      state.lastAuthCheck = now;
      loadSummary();
    }
  };
  ['asset.updated', 'asset.added', 'asset.deleted', 'library.changed'].forEach(function (name) {
    source.addEventListener(name, function (event) {
      var payload = {};
      try { payload = JSON.parse(event.data || '{}'); } catch (e) { /* ignore */ }
      scheduleRefresh(name, payload);
    });
  });
  source.addEventListener('transcode.progress', function (event) {
    var payload = {};
    try { payload = JSON.parse(event.data || '{}'); } catch (e) { /* ignore */ }
    if (payload.jobId && payload.jobId === state.transcodeJobId && state.detailAsset) {
      api('/api/v1/transcode/' + encodeURIComponent(payload.jobId))
        .then(function (job) { pollTranscode(state.detailAsset.id, job); })
        .catch(function () { /* 轮询兜底 */ });
    }
  });
  source.addEventListener('device.updated', function (event) {
    var payload = {};
    try { payload = JSON.parse(event.data || '{}'); } catch (e) { /* ignore */ }
    if (state.device && payload.deviceId === state.device.id) loadSummary();
  });
  source.addEventListener('device.revoked', function (event) {
    var payload = {};
    try { payload = JSON.parse(event.data || '{}'); } catch (e) { /* ignore */ }
    if (state.device && payload.deviceId === state.device.id) onUnauthorized();
  });
}

function stopEvents() {
  if (state.events) { state.events.close(); state.events = null; }
}

function scheduleRefresh(name, payload) {
  if (name === 'asset.deleted' && payload.assetId != null) {
    var idx = state.assets.findIndex(function (a) { return a.id === payload.assetId; });
    if (idx >= 0) state.assets.splice(idx, 1);
    if (state.detailAsset && state.detailAsset.id === payload.assetId) {
      toast('该素材已在电脑上删除');
      closeDetail();
    }
    renderGrid();
  }
  clearTimeout(state.refreshTimer);
  state.refreshTimer = setTimeout(function () {
    if (!state.token) return;
    var generation = ++state.listGeneration;
    state.loading = false;
    var keep = Math.max(90, state.assets.length);
    api(assetsUrl(0, Math.min(keep, 500))).then(function (data) {
      if (generation !== state.listGeneration) return;
      state.assets = data.items || [];
      state.offset = data.nextOffset != null ? data.nextOffset : state.assets.length;
      state.hasMore = !!data.hasMore;
      renderGrid();
      if (state.detailAsset) {
        var current = state.assets.find(function (a) { return a.id === state.detailAsset.id; });
        if (current) {
          state.detailIndex = state.assets.indexOf(current);
          state.detailAsset = Object.assign({}, state.detailAsset, current);
          renderDetail(state.detailAsset, true);
        }
      }
    }).catch(function () { /* 断线横幅已提示 */ });
    loadSummary();
    loadTags();
  }, 600);
}

/* ---------------- Navigation / wiring ---------------- */

function switchTab(name) {
  document.querySelectorAll('.tabbar .tab').forEach(function (tab) {
    tab.classList.toggle('active', tab.dataset.tab === name);
  });
  ['home', 'folders', 'tags', 'me'].forEach(function (n) {
    $('tab-' + n).hidden = n !== name;
  });
  if (name === 'folders') loadFolders();
  if (name === 'tags') loadTags();
  if (name === 'me') { loadSummary(); updateOfflineCacheStatus(); }
  window.scrollTo(0, 0);
}

function init() {
  $('pairButton').addEventListener('click', function () {
    var code = $('pairCode').value.trim();
    if (!code) { showPair('请输入配对码。'); return; }
    doPair(code);
  });
  $('pairCode').addEventListener('keydown', function (e) {
    if (e.key === 'Enter') $('pairButton').click();
  });

  document.querySelectorAll('.tabbar .tab').forEach(function (tab) {
    tab.addEventListener('click', function () { switchTab(tab.dataset.tab); });
  });

  var searchTimer = null;
  $('searchInput').addEventListener('input', function (e) {
    clearTimeout(searchTimer);
    searchTimer = setTimeout(function () {
      state.filter.query = e.target.value.trim();
      reloadAssets();
    }, 350);
  });

  $('typeChips').addEventListener('click', function (e) {
    var chip = e.target.closest('.chip');
    if (!chip) return;
    if (chip.dataset.favorite) {
      state.filter.favorite = true;
      state.filter.type = '';
    } else {
      state.filter.favorite = false;
      state.filter.type = chip.dataset.type || '';
    }
    syncTypeChips();
    reloadAssets();
  });

  $('filterClear').addEventListener('click', function () {
    setFilter({}, '');
  });

  $('grid').addEventListener('click', function (e) {
    var tile = e.target.closest('.tile');
    if (tile) openDetail(Number(tile.dataset.index));
  });

  if ('IntersectionObserver' in window) {
    new IntersectionObserver(function (entries) {
      if (entries.some(function (en) { return en.isIntersecting; })) loadMore();
    }, { rootMargin: '600px' }).observe($('gridSentinel'));
  }

  $('folderList').addEventListener('click', function (e) {
    var btn = e.target.closest('[data-root]');
    if (btn) setFilter({ rootId: Number(btn.dataset.root) }, '文件夹：' + btn.dataset.name);
  });
  $('albumList').addEventListener('click', function (e) {
    var btn = e.target.closest('[data-album]');
    if (btn) setFilter({ albumId: Number(btn.dataset.album) }, '相册：' + btn.dataset.name);
  });
  $('gridRetry').addEventListener('click', function () { reloadAssets(); });
  $('captionSaveButton').addEventListener('click', saveCaption);
  $('captionInput').addEventListener('keydown', function (e) {
    if (e.key === 'Enter') saveCaption();
  });
  $('smartList').addEventListener('click', function (e) {
    var btn = e.target.closest('[data-smart]');
    if (btn) setFilter({ smartFolderId: Number(btn.dataset.smart) }, '智能文件夹：' + btn.dataset.name);
  });
  $('tagCloud').addEventListener('click', function (e) {
    var btn = e.target.closest('[data-tag]');
    if (btn) setFilter({ tag: btn.dataset.tag }, '标签：' + btn.dataset.tag);
  });

  $('detailClose').addEventListener('click', closeDetail);
  $('detailFavorite').addEventListener('click', toggleFavorite);
  $('detailRating').addEventListener('click', function (e) {
    var btn = e.target.closest('[data-rating]');
    if (btn) setRating(Number(btn.dataset.rating));
  });
  $('detailColors').addEventListener('click', function (e) {
    var btn = e.target.closest('[data-color]');
    if (btn) setColor(btn.dataset.color || null);
  });
  $('detailDelete').addEventListener('click', deleteCurrent);
  $('detailPrev').addEventListener('click', function () { openDetail(state.detailIndex - 1); });
  $('detailNext').addEventListener('click', function () {
    if (state.detailIndex + 1 < state.assets.length) openDetail(state.detailIndex + 1);
    else if (state.hasMore) loadMore().then(function () { openDetail(state.detailIndex + 1); });
  });
  $('detailTags').addEventListener('click', function (e) {
    var btn = e.target.closest('[data-remove-tag]');
    if (btn) changeTags([], [btn.dataset.removeTag]);
  });
  function addTagFromInput() {
    var value = $('tagInput').value.trim();
    if (!value) return;
    $('tagInput').value = '';
    changeTags([value], []);
  }
  $('tagAddButton').addEventListener('click', addTagFromInput);
  $('tagInput').addEventListener('keydown', function (e) {
    if (e.key === 'Enter') addTagFromInput();
  });
  $('transcodeButton').addEventListener('click', startTranscode);
  $('transcodePresets').addEventListener('click', function (e) {
    var chip = e.target.closest('[data-preset]');
    if (!chip) return;
    state.transcodePreset = chip.dataset.preset;
    $('transcodePresets').querySelectorAll('.chip').forEach(function (c) {
      c.classList.toggle('active', c === chip);
    });
  });
  $('transcodePause').addEventListener('click', function () { transcodeControl('pause'); });
  $('transcodeCancel').addEventListener('click', function () { transcodeControl('cancel'); });
  $('transcodeRetry').addEventListener('click', function () {
    var label = $('transcodeRetry').textContent;
    transcodeControl(label.indexOf('继续') >= 0 ? 'resume' : 'retry');
  });

  var touchX = null;
  $('detailMedia').addEventListener('touchstart', function (e) {
    touchX = e.changedTouches[0].clientX;
  }, { passive: true });
  $('detailMedia').addEventListener('touchend', function (e) {
    if (touchX == null) return;
    var dx = e.changedTouches[0].clientX - touchX;
    touchX = null;
    if (Math.abs(dx) < 60) return;
    if (dx < 0) $('detailNext').click(); else $('detailPrev').click();
  }, { passive: true });

  $('httpsMigrate').addEventListener('click', migrateToHttps);
  var pairGo = $('pairHttpsGo');
  if (pairGo) pairGo.addEventListener('click', function () {
    if (state.serverInfo && state.serverInfo.httpsUrl) location.href = state.serverInfo.httpsUrl + '/';
  });
  loadServerInfo();

  $('uploadInput').addEventListener('change', function (e) {
    queueUploads(e.target.files);
    e.target.value = '';
  });
  $('uploadList').addEventListener('click', function (e) {
    var retry = e.target.closest('[data-upload-retry]');
    var remove = e.target.closest('[data-upload-remove]');
    if (retry) enqueueUpload(uploadItems[Number(retry.dataset.uploadRetry)]);
    if (remove) {
      var removed = uploadItems.splice(Number(remove.dataset.uploadRemove), 1)[0];
      if (removed && removed.status !== 'done') discardUpload(removed);
      renderUploads();
    }
  });

  $('cacheFavoritesButton').addEventListener('click', cacheFavorites);
  $('clearFavoritesButton').addEventListener('click', clearFavoritesCache);

  $('castDiscover').addEventListener('click', castDiscover);
  $('castLinkButton').addEventListener('click', castLink);
  $('castPanel').addEventListener('click', function (e) {
    var play = e.target.closest('[data-cast-play]');
    var stop = e.target.closest('[data-cast-stop]');
    if (play) castPlay(play.dataset.castPlay);
    if (stop) castStop(stop.dataset.castStop);
  });

  $('disconnectButton').addEventListener('click', function () {
    if (!confirm('断开与这台电脑的配对？之后需要重新扫码配对。')) return;
    var notified = true;
    api('/api/v1/device/self', { method: 'DELETE' })
      .catch(function () { notified = false; })
      .then(function () {
        onUnauthorized();
        toast(notified
          ? '已断开配对，电脑端已撤销这台设备'
          : '断开未送达电脑：本地已清除配对与缓存，但电脑端可能仍保留这台设备，请在电脑「局域网」页手动撤销');
      });
  });

  // Appearance: light (default) / dark / system, persisted on this phone.
  function applyThemeChoice(choice) {
    try {
      document.documentElement.dataset.theme = choice;
      localStorage.setItem('reelisle-theme', choice);
    } catch (e) { /* private mode */ }
    document.querySelectorAll('#themeRow button').forEach(function (b) {
      b.classList.toggle('active', b.dataset.themeChoice === choice);
    });
  }
  var savedTheme = 'light';
  try { savedTheme = localStorage.getItem('reelisle-theme') || 'light'; } catch (e) {}
  applyThemeChoice(savedTheme);
  document.querySelectorAll('#themeRow button').forEach(function (b) {
    b.addEventListener('click', function () { applyThemeChoice(b.dataset.themeChoice); });
  });

  window.addEventListener('online', function () {
    if (state.token) { loadSummary(); scheduleRefresh('library.changed', {}); }
  });
  window.addEventListener('offline', function () { setConnected(false); });

  if ('serviceWorker' in navigator) {
    navigator.serviceWorker.register('/sw.js').catch(function () {
      /* HTTP 局域网下不可用，Me 页与顶部横幅会说明并引导迁移 HTTPS */
    });
  }

  var params = new URLSearchParams(location.search);
  var ticketFromUrl = params.get('ticket');
  var codeFromUrl = params.get('code');
  if (ticketFromUrl) {
    showPair();
    doTicketPair(ticketFromUrl.trim());
  } else if (codeFromUrl && !state.token) {
    $('pairCode').value = codeFromUrl;
    showPair();
    doPair(codeFromUrl.trim());
  } else if (state.token) {
    if (codeFromUrl) history.replaceState(null, '', location.pathname);
    enterApp();
  } else {
    showPair();
  }
}

document.addEventListener('DOMContentLoaded', init);
