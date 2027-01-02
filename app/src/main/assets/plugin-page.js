(function (root) {
  'use strict';

  var win = root || (typeof window !== 'undefined' ? window : globalThis);
  var rawConfig = win.__litePage && typeof win.__litePage === 'object' ? win.__litePage : {};
  var MAX_STRING = 65536;
  var MAX_PAYLOAD_BYTES = 48 * 1024;
  var MAX_MESSAGE_CHARS = MAX_STRING;
  var MAX_PENDING = 64;
  var MAX_QUEUE = 128;
  var MAX_EVENTS_DELIVERIES = 128;
  var MAX_FETCH_BYTES = 16 * 1024 * 1024;
  var MAX_CHUNK_BYTES = 64 * 1024;
  var MAX_CHUNK_BASE64 = 128 * 1024;
  var MAX_CHUNKS = 512;
  var MAX_INCOMING_CHARS = 272 * 1024;
  var MAX_DEPTH = 16;
  var REQUEST_TIMEOUT_MS = 30000;
  var DRAFT_TIMEOUT_MS = 5000;

  function safeString(value, max) {
    return typeof value === 'string' && value.length > 0 && value.length <= (max || MAX_STRING) ? value : '';
  }

  var pageId = safeString(rawConfig.pageId, MAX_STRING);
  var pluginId = safeString(rawConfig.pluginId, MAX_STRING);
  var surface = typeof rawConfig.surface === 'string' ? rawConfig.surface : '';
  var entry = typeof rawConfig.entry === 'string' ? rawConfig.entry.slice(0, 1024) : '';
  var channels = new Set();
  if (Array.isArray(rawConfig.channels)) {
    var channelLimit = Math.min(rawConfig.channels.length, 64);
    for (var ci = 0; ci < channelLimit; ci++) {
      if (typeof rawConfig.channels[ci] === 'string' && rawConfig.channels[ci].length <= MAX_STRING) {
        channels.add(rawConfig.channels[ci]);
      }
    }
  }
  var unreadVersion = Number.isSafeInteger(rawConfig.unreadAt) ? rawConfig.unreadAt : undefined;
  var initialTheme = rawConfig.theme === 'dark' ? 'dark' : 'light';
  var initialColors = {};
  if (rawConfig.colors && typeof rawConfig.colors === 'object' && !Array.isArray(rawConfig.colors)) {
    var colorKeys = Object.keys(rawConfig.colors).slice(0, 256);
    for (var ck = 0; ck < colorKeys.length; ck++) {
      var colorKey = colorKeys[ck];
      var colorValue = rawConfig.colors[colorKey];
      if (/^[a-zA-Z0-9_-]{1,64}$/.test(colorKey) && typeof colorValue === 'string' &&
          colorValue.length > 0 && colorValue.length <= 1024) {
        initialColors[colorKey] = colorValue;
      }
    }
  }
  // Paths are exact bundle keys. Resolve relative requests once against the document.
  var assetPaths = new Set(Array.isArray(rawConfig.assets) ? rawConfig.assets : []);
  assetPaths.delete(entry);

  var doc = win.document || (typeof document !== 'undefined' ? document : null);
  var loc = win.location || (typeof location !== 'undefined' ? location : null);
  var URLImpl = typeof win.URL === 'function' ? win.URL : (typeof URL === 'function' ? URL : null);
  var ResponseImpl = typeof win.Response === 'function' ? win.Response : (typeof Response === 'function' ? Response : null);
  var BlobImpl = typeof win.Blob === 'function' ? win.Blob : (typeof Blob === 'function' ? Blob : null);
  var atobImpl = typeof win.atob === 'function' ? win.atob : (typeof atob === 'function' ? atob : null);
  var encoder = typeof win.TextEncoder === 'function' ? new win.TextEncoder() :
    (typeof TextEncoder === 'function' ? new TextEncoder() : null);
  var originalFetch = typeof win.fetch === 'function' ? win.fetch.bind(win) : null;

  function setTimer(fn, ms) {
    if (typeof win.setTimeout === 'function') return win.setTimeout(fn, ms);
    return setTimeout(fn, ms);
  }
  function clearTimer(id) {
    if (id === undefined || id === null) return;
    if (typeof win.clearTimeout === 'function') win.clearTimeout(id);
    else if (typeof clearTimeout === 'function') clearTimeout(id);
  }
  function nextFrame(fn) {
    if (typeof win.requestAnimationFrame === 'function') return win.requestAnimationFrame(fn);
    if (typeof requestAnimationFrame === 'function') return requestAnimationFrame(fn);
    Promise.resolve().then(fn);
  }
  function microtask(fn) {
    if (typeof win.queueMicrotask === 'function') return win.queueMicrotask(fn);
    Promise.resolve().then(fn);
  }
  function utf8Length(value) {
    if (encoder) return encoder.encode(value).length;
    var length = 0;
    for (var i = 0; i < value.length; i++) {
      var code = value.charCodeAt(i);
      if (code < 0x80) length += 1;
      else if (code < 0x800) length += 2;
      else if (code >= 0xD800 && code <= 0xDBFF && i + 1 < value.length) {
        var next = value.charCodeAt(i + 1);
        if (next >= 0xDC00 && next <= 0xDFFF) { length += 4; i++; }
        else length += 3;
      } else length += 3;
    }
    return length;
  }
  function jsonDepth(text) {
    var depth = 0, max = 0, inString = false, escaped = false;
    for (var i = 0; i < text.length; i++) {
      var ch = text[i];
      if (inString) {
        if (escaped) escaped = false;
        else if (ch === '\\') escaped = true;
        else if (ch === '"') inString = false;
      } else if (ch === '"') inString = true;
      else if (ch === '{' || ch === '[') { depth++; if (depth > max) max = depth; }
      else if (ch === '}' || ch === ']') depth--;
    }
    return max;
  }
  function payloadJson(value) {
    var text;
    try { text = JSON.stringify(value); } catch (ignored) { throw new Error('PLUGIN_PAYLOAD_INVALID'); }
    if (text === undefined) return undefined;
    if (typeof text !== 'string') throw new Error('PLUGIN_PAYLOAD_INVALID');
    var size = typeof value === 'string' ? utf8Length(value) : utf8Length(text);
    if (size > MAX_PAYLOAD_BYTES) throw new Error('PLUGIN_PAYLOAD_TOO_LARGE');
    if (jsonDepth(text) > MAX_DEPTH) throw new Error('PLUGIN_PAYLOAD_TOO_DEEP');
    return text;
  }

  var closed = false;
  var active = false;
  var trustedPort = null;
  var connected = false;
  var queue = [];
  var requestCounter = 0;
  var delivered = 0;
  var channelsByName = new Map();
  var backListeners = new Set();
  var lifecycleListeners = new Set();
  var unreadListeners = new Set();
  var pending = new Map();
  var localRequests = new Map();
  var receivedDeliveries = new Set();

  var virtualOrigin = '';
  if (loc) {
    if (typeof loc.origin === 'string' && loc.origin && loc.origin !== 'null') virtualOrigin = loc.origin;
    else if (typeof loc.href === 'string' && URLImpl) {
      try { virtualOrigin = new URLImpl(loc.href).origin; } catch (ignored) {}
    }
  }
  var baseHref = (loc && typeof loc.href === 'string' && /^https?:\/\//i.test(loc.href)) ? loc.href :
    ((virtualOrigin || 'https://lite.invalid') + '/' + entry.replace(/^\/+/, ''));

  function applyTheme(theme, colors) {
    if (!doc || !doc.documentElement) return;
    var rootEl = doc.documentElement;
    if (theme === 'light' || theme === 'dark') {
      if (rootEl.dataset) {
        rootEl.dataset.theme = theme;
        rootEl.dataset.mobile = 'true';
      }
      if (rootEl.classList && typeof rootEl.classList.toggle === 'function') {
        rootEl.classList.toggle('dark', theme === 'dark');
      }
      if (rootEl.style) rootEl.style.colorScheme = theme;
    }
    if (colors && typeof colors === 'object' && !Array.isArray(colors) && rootEl.style &&
        typeof rootEl.style.setProperty === 'function') {
      var keys = Object.keys(colors).slice(0, 256);
      for (var i = 0; i < keys.length; i++) {
        var key = keys[i];
        var value = colors[key];
        if (/^[a-zA-Z0-9_-]{1,64}$/.test(key) && typeof value === 'string' &&
            value.length > 0 && value.length <= 1024) {
          rootEl.style.setProperty('--' + key, value);
        }
      }
    }
  }
  applyTheme(initialTheme, initialColors);
  if (doc && typeof doc.addEventListener === 'function') {
    doc.addEventListener('DOMContentLoaded', function () { applyTheme(initialTheme, initialColors); }, { once: true });
  }

  function serializeMessage(message) {
    if (typeof message.type !== 'string' || !message.type) throw new Error('PLUGIN_MESSAGE_INVALID');
    if (!pageId) throw new Error('PLUGIN_PAGE_INVALID');
    var full = {};
    var keys = Object.keys(message);
    for (var i = 0; i < keys.length; i++) {
      var key = keys[i];
      if (key === 'pageId') continue;
      var value = message[key];
      if (value === undefined) continue;
      if (typeof value === 'string' && value.length > MAX_STRING) throw new Error('PLUGIN_MESSAGE_TOO_LARGE');
      full[key] = value;
    }
    full.pageId = pageId;
    var raw;
    try { raw = JSON.stringify(full); } catch (ignored) { throw new Error('PLUGIN_MESSAGE_INVALID'); }
    if (typeof raw !== 'string' || raw.length > MAX_MESSAGE_CHARS) throw new Error('PLUGIN_MESSAGE_TOO_LARGE');
    return raw;
  }

  function enqueueEntry(message) {
    if (closed) throw new Error('PLUGIN_PAGE_CLOSED');
    var raw = serializeMessage(message);
    var entry = { raw: raw, cancelled: false };
    if (connected && trustedPort) {
      try { trustedPort.postMessage(raw); }
      catch (ignored) { throw new Error('PLUGIN_PAGE_CLOSED'); }
      return entry;
    }
    if (queue.length >= MAX_QUEUE) throw new Error('PLUGIN_QUEUE_FULL');
    queue.push(entry);
    return entry;
  }
  function fire(message) {
    try { enqueueEntry(message); } catch (ignored) {}
  }

  function removePending(map, id, reason) {
    var waiter = map.get(id);
    if (!waiter) return;
    map.delete(id);
    clearTimer(waiter.timer);
    if (waiter.queued) waiter.queued.cancelled = true;
    waiter.reject(new Error(reason));
  }
  function abortAll(reason) {
    var ids = Array.from(pending.keys());
    for (var i = 0; i < ids.length; i++) removePending(pending, ids[i], reason);
    var localIds = Array.from(localRequests.keys());
    for (var j = 0; j < localIds.length; j++) removePending(localRequests, localIds[j], reason);
    for (var q = 0; q < queue.length; q++) queue[q].cancelled = true;
    queue.length = 0;
  }

  function requestReply(map, id, message, timeoutMs, timeoutCode) {
    if (!/^[A-Za-z0-9_.:-]{1,64}$/.test(id)) throw new Error('PLUGIN_REQUEST_INVALID');
    if (closed) throw new Error('PLUGIN_PAGE_CLOSED');
    if (pending.size + localRequests.size >= MAX_PENDING) throw new Error('PLUGIN_REQUEST_LIMIT');
    return new Promise(function (resolve, reject) {
      var waiter = { resolve: resolve, reject: reject, timer: null, queued: null };
      waiter.timer = setTimer(function () {
        if (map.get(id) !== waiter) return;
        map.delete(id);
        if (waiter.queued) waiter.queued.cancelled = true;
        reject(new Error(timeoutCode));
      }, timeoutMs);
      map.set(id, waiter);
      try {
        var entry = enqueueEntry(message);
        if (map.get(id) === waiter) waiter.queued = entry;
      } catch (error) {
        if (map.get(id) === waiter) {
          map.delete(id);
          clearTimer(waiter.timer);
          reject(error);
        }
      }
    });
  }

  function localRequest(type, key, value) {
    var id = 'local:' + (++requestCounter);
    var message = { type: type, id: id, key: key };
    if (type === 'draft:set') message.value = value;
    return requestReply(localRequests, id, message, DRAFT_TIMEOUT_MS, 'PLUGIN_DRAFT_UNCONFIRMED');
  }

  function makeEvent(data) {
    var messageEventCtor = typeof win.MessageEvent === 'function' ? win.MessageEvent :
      (typeof MessageEvent === 'function' ? MessageEvent : null);
    if (messageEventCtor) {
      try { return new messageEventCtor('message', { data: data }); } catch (ignored) {}
    }
    return { type: 'message', data: data };
  }
  class MobileBroadcastChannel {
    constructor(name) {
      if (typeof name !== 'string' || !channels.has(name)) {
        throw new Error('PLUGIN_CHANNEL_UNAVAILABLE');
      }
      this.name = name;
      this.onmessage = null;
      this._listeners = new Set();
      this._closed = false;
      var group = channelsByName.get(name);
      if (!group) { group = new Set(); channelsByName.set(name, group); }
      group.add(this);
    }
    addEventListener(type, listener) {
      if (type === 'message' && typeof listener === 'function' && !this._closed) this._listeners.add(listener);
    }
    removeEventListener(type, listener) {
      if (type === 'message') this._listeners.delete(listener);
    }
    postMessage(data) {
      if (this._closed) throw new Error('PLUGIN_CHANNEL_CLOSED');
      payloadJson(data);
      fire({ type: 'post', channel: this.name, data: data });
    }
    close() {
      this._closed = true;
      var group = channelsByName.get(this.name);
      if (group) {
        group.delete(this);
        if (group.size === 0) channelsByName.delete(this.name);
      }
      this._listeners.clear();
    }
  }
  MobileBroadcastChannel.prototype._dispatch = function (data) {
    if (this._closed) return;
    var event = makeEvent(data);
    var listeners = Array.from(this._listeners);
    for (var i = 0; i < listeners.length; i++) {
      try { listeners[i].call(this, event); } catch (ignored) {}
    }
    if (typeof this.onmessage === 'function') {
      try { this.onmessage.call(this, event); } catch (ignored) {}
    }
  };

  var cindyMobileApi = Object.freeze({
    version: 1,
    setNavigation: function (canGoBack, title) {
      var message = { type: 'navigation', canGoBack: canGoBack === true };
      if (typeof title === 'string' && title.length <= MAX_STRING) message.title = title;
      fire(message);
    },
    onBack: function (listener) {
      if (typeof listener !== 'function') return function () {};
      backListeners.add(listener);
      return function () { backListeners.delete(listener); };
    },
    onLifecycle: function (listener) {
      if (typeof listener !== 'function') return function () {};
      lifecycleListeners.add(listener);
      return function () { lifecycleListeners.delete(listener); };
    },
    onUnread: function (listener) {
      if (typeof listener !== 'function') return function () {};
      unreadListeners.add(listener);
      if (Number.isSafeInteger(unreadVersion)) {
        var version = unreadVersion;
        microtask(function () {
          if (unreadListeners.has(listener) && unreadVersion === version) {
            try { listener(version); } catch (ignored) {}
          }
        });
      }
      return function () { unreadListeners.delete(listener); };
    },
    contentRendered: function (version) {
      if (surface !== 'panel' || !Number.isSafeInteger(version) || version !== unreadVersion) return;
      nextFrame(function () {
        if (!closed && active && version === unreadVersion) {
          fire({ type: 'content-rendered', seenAt: version });
        }
      });
    },
    openTask: function (taskId) {
      if (typeof taskId !== 'string' || taskId.length > MAX_STRING) return;
      fire({ type: 'link', url: 'cindy://sessions/' + encodeURIComponent(taskId) });
    },
    readDraft: function (key) {
      if (typeof key !== 'string' || !/^[a-zA-Z0-9._-]{1,64}$/.test(key)) {
        return Promise.reject(new Error('PLUGIN_DRAFT_UNCONFIRMED'));
      }
      return localRequest('draft:get', key);
    },
    writeDraft: function (key, value) {
      if (typeof key !== 'string' || !/^[a-zA-Z0-9._-]{1,64}$/.test(key)) {
        return Promise.reject(new Error('PLUGIN_DRAFT_UNCONFIRMED'));
      }
      try { payloadJson(value); }
      catch (error) { return Promise.reject(error); }
      return localRequest('draft:set', key, value);
    }
  });
  try {
    Object.defineProperty(win, 'cindyMobile', {
      value: cindyMobileApi, writable: false, enumerable: true, configurable: false
    });
  } catch (ignored) { win.cindyMobile = cindyMobileApi; }
  try {
    Object.defineProperty(win, 'BroadcastChannel', {
      value: MobileBroadcastChannel, writable: false, enumerable: true, configurable: true
    });
  } catch (ignored) { win.BroadcastChannel = MobileBroadcastChannel; }

  function forbiddenUrlChar(ch) {
    var code = ch.charCodeAt(0);
    return code <= 0x1f || code === 0x7f || ch === '\\';
  }
  function rawSafePath(rawUrl) {
    if (typeof rawUrl !== 'string' || rawUrl.length === 0 || rawUrl.length > MAX_STRING) {
      throw new Error('PLUGIN_URL_DENIED');
    }
    for (var c = 0; c < rawUrl.length; c++) {
      if (forbiddenUrlChar(rawUrl[c])) throw new Error('PLUGIN_URL_DENIED');
    }
    var remainder = rawUrl;
    var scheme = /^([a-zA-Z][a-zA-Z0-9+.-]*):/.exec(remainder);
    if (scheme) {
      remainder = remainder.slice(scheme[0].length);
      if (remainder.indexOf('//') === 0) {
        var slash = remainder.indexOf('/', 2);
        remainder = slash < 0 ? '' : remainder.slice(slash);
      }
    } else if (remainder.indexOf('//') === 0) {
      var protocolSlash = remainder.indexOf('/', 2);
      remainder = protocolSlash < 0 ? '' : remainder.slice(protocolSlash);
    }
    var end = remainder.length;
    for (var i = 0; i < remainder.length; i++) {
      if (remainder[i] === '?' || remainder[i] === '#') { end = i; break; }
    }
    var path = remainder.slice(0, end);
    if (path.charAt(0) !== '/') path = '/' + path;
    var decoded;
    try { decoded = decodeURIComponent(path); } catch (ignored) { throw new Error('PLUGIN_URL_DENIED'); }
    for (var d = 0; d < decoded.length; d++) {
      if (forbiddenUrlChar(decoded[d])) throw new Error('PLUGIN_URL_DENIED');
    }
    var pieces = decoded.split('/');
    for (var p = 0; p < pieces.length; p++) {
      if (pieces[p] === '.' || pieces[p] === '..') throw new Error('PLUGIN_URL_DENIED');
    }
    return decoded;
  }
  function parseUrl(rawUrl) {
    if (!URLImpl) throw new Error('PLUGIN_URL_DENIED');
    rawSafePath(rawUrl);
    var url;
    try { url = new URLImpl(rawUrl, baseHref); } catch (ignored) { throw new Error('PLUGIN_URL_DENIED'); }
    if (url.username || url.password) throw new Error('PLUGIN_URL_DENIED');
    var sameOrigin = virtualOrigin && url.origin === virtualOrigin &&
      (url.protocol === 'https:' || url.protocol === 'http:');
    var ghost = url.protocol === 'cindy-ghost:' && pluginId && url.host === pluginId && !url.port;
    if (!sameOrigin && !ghost) throw new Error('PLUGIN_URL_DENIED');
    var resolvedPath;
    try { resolvedPath = decodeURIComponent(url.pathname || '/'); } catch (ignored) {
      throw new Error('PLUGIN_URL_DENIED');
    }
    if (resolvedPath.indexOf('//') === 0 || /[?#]/.test(resolvedPath)) throw new Error('PLUGIN_URL_DENIED');
    if (resolvedPath.charAt(0) !== '/') resolvedPath = '/' + resolvedPath;
    for (var r = 0; r < resolvedPath.length; r++) {
      if (forbiddenUrlChar(resolvedPath.charAt(r))) throw new Error('PLUGIN_URL_DENIED');
    }
    var resolvedParts = resolvedPath.split('/');
    for (var p = 0; p < resolvedParts.length; p++) {
      if (resolvedParts[p] === '.' || resolvedParts[p] === '..') throw new Error('PLUGIN_URL_DENIED');
    }
    return { url: url, path: resolvedPath, sameOrigin: !!sameOrigin, ghost: ghost };
  }

  function manualBase64(value) {
    var alphabet = 'ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/';
    var body = value.replace(/=+$/, '');
    var length = Math.floor(body.length * 3 / 4);
    var bytes = new Uint8Array(length);
    var buffer = 0, bits = 0, position = 0;
    for (var i = 0; i < body.length; i++) {
      var digit = alphabet.indexOf(body.charAt(i));
      if (digit < 0) throw new Error('PLUGIN_RESPONSE_INVALID');
      buffer = (buffer << 6) | digit;
      bits += 6;
      if (bits >= 8) {
        bits -= 8;
        bytes[position++] = (buffer >> bits) & 0xff;
      }
    }
    return position === length ? bytes : bytes.slice(0, position);
  }
  function decodeBase64Chunk(value) {
    if (typeof value !== 'string' || value.length > MAX_CHUNK_BASE64 || value.length % 4 !== 0 ||
        !/^[A-Za-z0-9+/]*={0,2}$/.test(value)) {
      throw new Error('PLUGIN_RESPONSE_INVALID');
    }
    var bytes;
    if (atobImpl) {
      var binary;
      try { binary = atobImpl(value); } catch (ignored) { throw new Error('PLUGIN_RESPONSE_INVALID'); }
      if (binary.length > MAX_CHUNK_BYTES) throw new Error('PLUGIN_RESPONSE_TOO_LARGE');
      bytes = new Uint8Array(binary.length);
      for (var i = 0; i < binary.length; i++) bytes[i] = binary.charCodeAt(i);
    } else {
      bytes = manualBase64(value);
    }
    if (bytes.length > MAX_CHUNK_BYTES) throw new Error('PLUGIN_RESPONSE_TOO_LARGE');
    return bytes;
  }
  function validateResponseChunk(result, currentOffset) {
    if (!result || typeof result !== 'object' || Array.isArray(result)) {
      throw new Error('PLUGIN_RESPONSE_INVALID');
    }
    if (!Number.isSafeInteger(result.status) || result.status < 100 || result.status > 599) {
      throw new Error('PLUGIN_RESPONSE_INVALID');
    }
    if (typeof result.mime !== 'string' || result.mime.length === 0 || result.mime.length > 512 ||
        /[\u0000-\u001f\u007f]/.test(result.mime)) {
      throw new Error('PLUGIN_RESPONSE_INVALID');
    }
    var bytes = decodeBase64Chunk(result.base64);
    var next = result.nextOffset;
    if (next !== undefined && next !== null) {
      if (!Number.isSafeInteger(next) || bytes.length === 0 || next !== (currentOffset || 0) + bytes.length ||
          next > MAX_FETCH_BYTES) {
        throw new Error('PLUGIN_RESPONSE_INVALID');
      }
    } else {
      next = undefined;
    }
    var revision = result.revision;
    if (revision !== undefined && revision !== null && typeof revision !== 'string') {
      throw new Error('PLUGIN_RESPONSE_INVALID');
    }
    if (typeof revision === 'string' && (revision.length === 0 || revision.length > 1024)) {
      throw new Error('PLUGIN_RESPONSE_INVALID');
    }
    return { status: result.status, mime: result.mime, bytes: bytes, nextOffset: next, revision: revision };
  }
  function makeResponse(status, mime, parts) {
    if (!ResponseImpl) throw new Error('PLUGIN_RESPONSE_UNAVAILABLE');
    var noBody = status === 204 || status === 205 || status === 304;
    var body = null;
    if (!noBody) {
      if (typeof BlobImpl === 'function') body = new BlobImpl(parts, { type: mime });
      else {
        var total = 0;
        for (var p = 0; p < parts.length; p++) total += parts[p].length;
        var merged = new Uint8Array(total);
        var at = 0;
        for (var q = 0; q < parts.length; q++) { merged.set(parts[q], at); at += parts[q].length; }
        body = merged;
      }
    }
    return new ResponseImpl(body, { status: status, headers: { 'content-type': mime } });
  }
  function wakeResponse() {
    if (!ResponseImpl) throw new Error('PLUGIN_RESPONSE_UNAVAILABLE');
    return new ResponseImpl(JSON.stringify({ ok: true }), {
      status: 200, headers: { 'content-type': 'application/json' }
    });
  }

  function bridgeFetch(parsed, method, body) {
    var pathWithSearch = parsed.url.pathname + parsed.url.search;
    if (pathWithSearch.length > 2048) throw new Error('PLUGIN_URL_DENIED');
    var parts = [];
    var totalBytes = 0;
    var offset;
    var revision;
    var status = 200;
    var mime = 'application/octet-stream';
    var chunkCount = 0;
    return new Promise(function (resolve, reject) {
      function nextChunk() {
        if (closed) { reject(new Error('PLUGIN_PAGE_CLOSED')); return; }
        chunkCount++;
        if (chunkCount > MAX_CHUNKS) { reject(new Error('PLUGIN_RESPONSE_TOO_LARGE')); return; }
        var id = String(++requestCounter);
        var message = {
          type: 'fetch', id: id, path: pathWithSearch, method: method
        };
        if (body !== undefined) message.body = body;
        if (offset !== undefined) message.offset = offset;
        if (revision !== undefined) message.revision = revision;
        var request;
        try { request = requestReply(pending, id, message, REQUEST_TIMEOUT_MS, 'PLUGIN_REQUEST_UNCONFIRMED'); }
        catch (error) { reject(error); return; }
        request.then(function (result) {
          var chunk;
          try { chunk = validateResponseChunk(result, offset); }
          catch (error) { reject(error); return; }
          if (chunkCount > 1 && (chunk.revision !== revision || chunk.status !== status || chunk.mime !== mime)) {
            reject(new Error('PLUGIN_RESPONSE_INVALID'));
            return;
          }
          if (chunk.revision !== undefined) revision = chunk.revision;
          status = chunk.status;
          mime = chunk.mime;
          totalBytes += chunk.bytes.length;
          if (totalBytes > MAX_FETCH_BYTES) {
            reject(new Error('PLUGIN_RESPONSE_TOO_LARGE'));
            return;
          }
          if (chunk.bytes.length > 0) parts.push(chunk.bytes);
          if (chunk.nextOffset !== undefined) {
            offset = chunk.nextOffset;
            nextChunk();
          } else {
            try { resolve(makeResponse(status, mime, parts)); }
            catch (error) { reject(error); }
          }
        }, reject);
      }
      nextChunk();
    });
  }

  async function liteFetch(input, init) {
    var rawUrl;
    if (typeof input === 'string') rawUrl = input;
    else if (URLImpl && typeof URLImpl === 'function' && input instanceof URLImpl) rawUrl = input.href;
    else if (input && typeof input === 'object' && typeof input.url === 'string') rawUrl = input.url;
    else throw new Error('PLUGIN_URL_DENIED');
    var parsed = parseUrl(rawUrl);
    var methodValue = init && init.method !== undefined ? init.method :
      (input && typeof input === 'object' && typeof input.method === 'string' ? input.method : 'GET');
    if (typeof methodValue !== 'string' || !/^[A-Za-z]{1,16}$/.test(methodValue)) {
      throw new Error('PLUGIN_REQUEST_INVALID');
    }
    var method = methodValue.toUpperCase();
    var body;
    if (init && init.body !== undefined) {
      if (typeof init.body !== 'string') throw new Error('PLUGIN_BODY_UNSUPPORTED');
      if (init.body.length > 32000 || utf8Length(init.body) > MAX_PAYLOAD_BYTES) throw new Error('PLUGIN_PAYLOAD_TOO_LARGE');
      body = init.body;
    }
    if (method !== 'GET' && !((method === 'POST' || method === 'PUT') && parsed.path === '/kv')) {
      throw new Error('PLUGIN_REQUEST_INVALID');
    }
    var assetPath = parsed.path.slice(1);
    if (parsed.path === '/wake') {
      return wakeResponse();
    }
    if (method === 'GET' && assetPaths.has(assetPath)) {
      if (!originalFetch) throw new Error('PLUGIN_REQUEST_UNAVAILABLE');
      // Never pass a page-controlled Request object or custom scheme to the native fetch.
      return originalFetch('/' + assetPath + parsed.url.search, { credentials: 'omit', redirect: 'error' });
    }
    return bridgeFetch(parsed, method, body);
  }
  win.fetch = liteFetch;

  function invokeListeners(listeners, argument) {
    var snapshot = Array.from(listeners);
    for (var i = 0; i < snapshot.length; i++) {
      try { snapshot[i](argument); } catch (ignored) {}
    }
  }
  function dispatchChannel(channelName, data) {
    var group = channelsByName.get(channelName);
    if (!group) return;
    var snapshot = Array.from(group);
    for (var i = 0; i < snapshot.length; i++) {
      try { snapshot[i]._dispatch(data); } catch (ignored) {}
    }
  }
  function applyEvents(message) {
    if (message.unreadAt !== unreadVersion) {
      unreadVersion = Number.isSafeInteger(message.unreadAt) ? message.unreadAt : undefined;
      if (unreadVersion !== undefined) invokeListeners(unreadListeners, unreadVersion);
    }
    if (!Array.isArray(message.events)) return;
    for (var i = 0; i < message.events.length; i++) {
      var item = message.events[i];
      if (!item || typeof item !== 'object' || Array.isArray(item)) continue;
      if (!Number.isSafeInteger(item.sequence) || item.sequence <= delivered) continue;
      if (typeof item.channel !== 'string') continue;
      dispatchChannel(item.channel, item.data);
      delivered = item.sequence;
    }
    fire({ type: 'events-ack', sequence: delivered });
  }
  function settleDraft(message) {
    if (typeof message.id !== 'string') return;
    var waiter = localRequests.get(message.id);
    if (!waiter) return;
    localRequests.delete(message.id);
    clearTimer(waiter.timer);
    if (message.error) waiter.reject(new Error('PLUGIN_DRAFT_UNCONFIRMED'));
    else waiter.resolve(message.value);
  }
  function settleReply(message) {
    if (typeof message.id !== 'string') return;
    var waiter = pending.get(message.id);
    if (!waiter) return;
    pending.delete(message.id);
    clearTimer(waiter.timer);
    if (message.error) waiter.reject(new Error('PLUGIN_REQUEST_UNCONFIRMED'));
    else waiter.resolve(message.result);
  }
  function handlePortEvent(event) {
    if (closed) return;
    var data = typeof event === 'string' ? event : (event && event.data);
    if (typeof data !== 'string' || data.length > MAX_INCOMING_CHARS) return;
    var message;
    try { message = JSON.parse(data); } catch (ignored) { return; }
    if (!message || typeof message !== 'object' || Array.isArray(message)) return;
    if (message.pageId !== undefined && message.pageId !== pageId) return;
    if (Number.isSafeInteger(message.deliveryId)) {
      if (receivedDeliveries.has(message.deliveryId)) return;
      receivedDeliveries.add(message.deliveryId);
      if (receivedDeliveries.size > MAX_EVENTS_DELIVERIES) {
        receivedDeliveries.delete(receivedDeliveries.values().next().value);
      }
    }
    if (typeof message.type !== 'string') return;
    if (message.type === 'back') {
      invokeListeners(backListeners);
    } else if (message.type === 'lifecycle') {
      if (typeof message.active !== 'boolean') return;
      active = message.active;
      invokeListeners(lifecycleListeners, active);
    } else if (message.type === 'draft:reply') {
      settleDraft(message);
    } else if (message.type === 'reply') {
      settleReply(message);
    } else if (message.type === 'events') {
      applyEvents(message);
    } else if (message.type === 'theme') {
      if (message.theme === 'light' || message.theme === 'dark') {
        applyTheme(message.theme, message.colors && typeof message.colors === 'object' ? message.colors : {});
      }
    }
  }

  function attachPort(port) {
    port.onmessage = handlePortEvent;
    if (typeof port.start === 'function') {
      try { port.start(); } catch (ignored) {}
    }
  }
  function connectPort(port) {
    if (trustedPort || closed) return;
    trustedPort = port;
    connected = true;
    attachPort(port);
    try {
      var ready = serializeMessage({ type: 'ready' });
      port.postMessage(ready);
      var queued = queue.splice(0);
      for (var i = 0; i < queued.length; i++) {
        if (closed) break;
        if (queued[i].cancelled) continue;
        port.postMessage(queued[i].raw);
      }
    } catch (ignored) {
      closed = true;
      abortAll('PLUGIN_PAGE_CLOSED');
      try { if (typeof port.close === 'function') port.close(); } catch (ignoredClose) {}
    }
  }
  function onWindowMessage(event) {
    if (!event || event.data !== 'lite:port') return;
    if (event.isTrusted !== true) return;
    if (!event.ports || event.ports.length !== 1) return;
    if (trustedPort || closed) return;
    if (typeof event.origin === 'string' && event.origin && virtualOrigin &&
        event.origin !== virtualOrigin) return;
    var port = event.ports[0];
    if (!port || typeof port.postMessage !== 'function') return;
    // WebView.postWebMessage has no sending Window, unlike a page calling postMessage.
    if (event.source != null) return;
    if (typeof event.stopImmediatePropagation === 'function') event.stopImmediatePropagation();
    connectPort(port);
  }
  if (typeof win.addEventListener === 'function') {
    win.addEventListener('message', onWindowMessage, true);
  }

  if (doc && typeof doc.addEventListener === 'function') {
    doc.addEventListener('click', function (event) {
      var current = event && event.target;
      while (current && typeof current.getAttribute !== 'function') current = current.parentElement || null;
      var anchor = current;
      if (anchor && typeof anchor.closest === 'function') {
        try { anchor = anchor.closest('a[href]'); } catch (ignored) { anchor = null; }
      } else if (anchor && anchor.tagName && String(anchor.tagName).toUpperCase() !== 'A') {
        anchor = null;
      }
      if (!anchor || typeof anchor.getAttribute !== 'function') return;
      var href = anchor.getAttribute('href');
      if (typeof href !== 'string' || href.length === 0 || href.length > MAX_STRING || href.charAt(0) === '#') return;
      if (event.preventDefault) event.preventDefault();
      fire({ type: 'link', url: href });
    }, true);
    doc.addEventListener('error', function (event) {
      var target = event && event.target;
      if (!target || typeof target.tagName !== 'string') return;
      var tag = target.tagName.toUpperCase();
      if (tag !== 'IMG' && tag !== 'VIDEO' && tag !== 'AUDIO' && tag !== 'SOURCE') return;
      var source = target.currentSrc || (typeof target.getAttribute === 'function' ? target.getAttribute('src') : null);
      if (typeof source === 'string' && source.length > 0) fire({ type: 'resource-error' });
    }, true);
  }

  function onPageHide() {
    if (closed) return;
    closed = true;
    if (typeof win.removeEventListener === 'function') {
      try { win.removeEventListener('message', onWindowMessage, true); } catch (ignored) {}
    }
    abortAll('PLUGIN_PAGE_CLOSED');
    var groups = Array.from(channelsByName.values());
    for (var gi = 0; gi < groups.length; gi++) {
      var group = groups[gi];
      var members = Array.from(group);
      for (var mi = 0; mi < members.length; mi++) {
        try { members[mi].close(); } catch (ignored) {}
      }
    }
    channelsByName.clear();
    backListeners.clear();
    lifecycleListeners.clear();
    unreadListeners.clear();
    receivedDeliveries.clear();
    if (trustedPort && typeof trustedPort.close === 'function') {
      try { trustedPort.close(); } catch (ignored) {}
    }
    trustedPort = null;
    connected = false;
  }
  if (typeof win.addEventListener === 'function') {
    win.addEventListener('pagehide', onPageHide, { once: true });
  }
})(typeof window !== 'undefined' ? window : globalThis);
