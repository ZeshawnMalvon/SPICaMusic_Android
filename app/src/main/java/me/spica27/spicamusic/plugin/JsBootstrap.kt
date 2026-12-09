package me.spica27.spicamusic.plugin

/**
 * 注入到 JS 上下文的平台适配层。
 *
 * 插件里写的 `Platform.http.getText(...)` 最终都变成一次
 * `__host_call("http", "getText", "[...]")`，真正的实现在 Kotlin 侧。
 * 这样原生层完全不需要认识具体 API，也让宿主能力的扩展不涉及 C++。
 */
internal object JsBootstrap {
    val SCRIPT: String =
        """
        (function () {
          if (typeof __host_call !== 'function') {
            throw new Error('host bridge is missing');
          }

          function call(module, method, args) {
            var text = __host_call(module, method, JSON.stringify(args || []));
            if (text === '' || text === null || text === undefined) return null;
            try { return JSON.parse(text); } catch (e) { return null; }
          }

          function log(level) {
            return function (tag, message) {
              if (message === undefined) { message = tag; tag = ''; }
              __host_log('[' + level + ']' + (tag ? ' ' + tag : ''), String(message));
              return '';
            };
          }

          var Platform = {
            app: {
              getInfo: function () { return call('app', 'getInfo', []); },
              getUserAgent: function () { return call('app', 'getUserAgent', []); }
            },
            runtime: {
              getInfo: function () { return call('runtime', 'getInfo', []); }
            },
            cache: {
              get: function (key) { var v = call('cache', 'get', [key]); return v == null ? '' : v; },
              set: function (key, value, ttlMs) { call('cache', 'set', [key, String(value), ttlMs || 0]); },
              remove: function (key) { call('cache', 'remove', [key]); },
              clear: function () { call('cache', 'clear', []); }
            },
            crypto: {
              md5: function (text) { return call('crypto', 'md5', [text]); },
              aesEcbPkcs5EncryptBase64: function (text, key) { return call('crypto', 'aesEcbPkcs5EncryptBase64', [text, key]); },
              aesEcbPkcs5EncryptHex: function (text, key) { return call('crypto', 'aesEcbPkcs5EncryptHex', [text, key]); },
              aesEcbPkcs5DecryptBase64ToText: function (base64, key) { return call('crypto', 'aesEcbPkcs5DecryptBase64ToText', [base64, key]); }
            },
            base64: {
              encodeText: function (text) { return call('base64', 'encodeText', [text]); },
              decodeText: function (base64) { return call('base64', 'decodeText', [base64]); },
              encodeBytes: function (bytes) { return call('base64', 'encodeBytes', [bytes]); },
              decodeBytes: function (base64) { return call('base64', 'decodeBytes', [base64]) || []; },
              encodeUrlText: function (text) { return call('base64', 'encodeUrlText', [text]); },
              decodeUrlText: function (base64Url) { return call('base64', 'decodeUrlText', [base64Url]); },
              encodeUrlBytes: function (bytes) { return call('base64', 'encodeUrlBytes', [bytes]); },
              decodeUrlBytes: function (base64Url) { return call('base64', 'decodeUrlBytes', [base64Url]) || []; },
              toUrl: function (base64) { return call('base64', 'toUrl', [base64]); },
              fromUrl: function (base64Url) { return call('base64', 'fromUrl', [base64Url]); },
              dropBytes: function (base64, count) { return call('base64', 'dropBytes', [base64, count]); }
            },
            bytes: {
              xor: function (bytes, key) { return call('bytes', 'xor', [bytes, key]) || []; },
              xorBase64: function (base64, key) { return call('bytes', 'xorBase64', [base64, key]); }
            },
            compression: {
              inflateBytesToText: function (bytes) { return call('compression', 'inflateBytesToText', [bytes]); },
              inflateBase64ToText: function (base64) { return call('compression', 'inflateBase64ToText', [base64]); }
            },
            http: {
              getText: function (url, options) { return call('http', 'getText', [url, options || {}]); },
              postText: function (url, body, options) { return call('http', 'postText', [url, body, options || {}]); },
              postBytes: function (url, body, options) { return call('http', 'postBytes', [url, body, options || {}]); },
              get: function (url, options) { return call('http', 'get', [url, options || {}]); },
              post: function (url, body, options) { return call('http', 'post', [url, body, options || {}]); },
              getBytes: function (url, options) { return call('http', 'getBytes', [url, options || {}]); },
              postBytesResponse: function (url, body, options) { return call('http', 'postBytesResponse', [url, body, options || {}]); }
            },
            xml: {
              getRootAttributes: function (xml) { return call('xml', 'getRootAttributes', [xml]) || {}; },
              findElements: function (xml, query) { return call('xml', 'findElements', [xml, query]) || []; },
              removeElements: function (xml, query) { return call('xml', 'removeElements', [xml, query]); },
              replaceChildrenByAttr: function (xml, options) { return call('xml', 'replaceChildrenByAttr', [xml, options]); }
            },
            log: {
              debug: log('D'),
              warn: log('W'),
              error: log('E')
            }
          };

          globalThis.Platform = Platform;
          globalThis.app = Platform.app;
          globalThis.runtime = Platform.runtime;
        })();
        """.trimIndent()
}
