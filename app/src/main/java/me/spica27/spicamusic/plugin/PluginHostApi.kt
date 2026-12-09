package me.spica27.spicamusic.plugin

import android.content.Context
import android.util.Base64
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.spica27.spicamusic.plugin.js.QuickJsRuntime
import me.spica27.spicamusic.plugin.model.PluginManifest
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import timber.log.Timber
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.zip.Inflater
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

/**
 * 插件侧 `Platform.*` 的 Kotlin 实现。
 *
 * JS 里所有能力最终都汇到 [call]，参数是 JSON 数组、返回值是 JSON 文本。
 * 这样原生层不需要认识任何具体 API，新增能力只要在这里加一个分支。
 */
class PluginHostApi(
    private val context: Context,
    private val pluginId: String,
    private val runtimeVersionName: String,
) : QuickJsRuntime.HostBridge {
    private val json =
        Json {
            ignoreUnknownKeys = true
            isLenient = true
        }

    private val cacheEntries = mutableMapOf<String, CacheEntry>()

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient
            .Builder()
            .connectTimeout(DEFAULT_CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .readTimeout(DEFAULT_READ_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .followRedirects(true)
            .build()
    }

    /** 单次请求的客户端；超时设置不同时临时构建 */
    private fun clientFor(
        connectMs: Long,
        readMs: Long,
        followRedirects: Boolean,
    ): OkHttpClient =
        if (connectMs == DEFAULT_CONNECT_TIMEOUT_MS &&
            readMs == DEFAULT_READ_TIMEOUT_MS &&
            followRedirects
        ) {
            httpClient
        } else {
            httpClient
                .newBuilder()
                .connectTimeout(connectMs, TimeUnit.MILLISECONDS)
                .readTimeout(readMs, TimeUnit.MILLISECONDS)
                .followRedirects(followRedirects)
                .build()
        }

    override fun call(
        module: String,
        method: String,
        argsJson: String,
    ): String {
        val args =
            runCatching { json.parseToJsonElement(argsJson).jsonArray }
                .getOrElse { JsonArray(emptyList()) }
        return try {
            when (module) {
                "app" -> handleApp(method)
                "runtime" -> handleRuntime()
                "cache" -> handleCache(method, args)
                "log" -> handleLog(method, args)
                "crypto" -> handleCrypto(method, args)
                "base64" -> handleBase64(method, args)
                "bytes" -> handleBytes(method, args)
                "compression" -> handleCompression(method, args)
                "http" -> handleHttp(method, args)
                "xml" -> HostXml.handle(method, args)
                else -> jsonNull()
            }
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "宿主调用失败: $module.$method")
            jsonNull()
        }
    }

    // ── app / runtime / log ─────────────────────────────────────────────

    private fun handleApp(method: String): String =
        when (method) {
            "getInfo" ->
                buildJsonObject {
                    put("name", APP_NAME)
                    put("packageName", context.packageName)
                    put("versionName", runtimeVersionName)
                    put("versionCode", 0)
                    put("buildType", "release")
                    put("debug", false)
                }.toString()
            "getUserAgent" -> JsonPrimitive("$APP_NAME/$runtimeVersionName").toString()
            else -> jsonNull()
        }

    private fun handleRuntime(): String =
        buildJsonObject {
            put("pluginApiVersion", PluginManifest.PLUGIN_API_VERSION)
            put("hostApiVersion", PluginManifest.HOST_API_VERSION)
            put("engine", "quickjs")
            put("engineVersion", "0.14.0")
            put(
                "supportedHostApis",
                buildJsonArray {
                    SUPPORTED_HOST_APIS.forEach { add(JsonPrimitive(it)) }
                },
            )
        }.toString()

    private fun handleLog(
        method: String,
        args: JsonArray,
    ): String {
        val message =
            args
                .mapNotNull { runCatching { it.jsonPrimitive.content }.getOrNull() }
                .joinToString(" ")
        when (method) {
            "error" -> Timber.tag("Plugin/$pluginId").e("%s", message)
            "warn" -> Timber.tag("Plugin/$pluginId").w("%s", message)
            else -> Timber.tag("Plugin/$pluginId").d("%s", message)
        }
        return "{}"
    }

    // ── cache ───────────────────────────────────────────────────────────

    private fun handleCache(
        method: String,
        args: JsonArray,
    ): String =
        when (method) {
            "get" -> {
                val key = args.str(0)
                val entry = cacheEntries[key]
                if (entry == null || entry.isExpired()) {
                    if (entry != null) cacheEntries.remove(key)
                    JsonPrimitive("").toString()
                } else {
                    JsonPrimitive(entry.value).toString()
                }
            }
            "set" -> {
                val key = args.str(0)
                val value = args.str(1)
                val ttl = args.long(2, 0L)
                cacheEntries[key] =
                    CacheEntry(value = value, expiresAt = if (ttl > 0) System.currentTimeMillis() + ttl else 0L)
                "{}"
            }
            "remove" -> {
                cacheEntries.remove(args.str(0))
                "{}"
            }
            "clear" -> {
                cacheEntries.clear()
                "{}"
            }
            else -> jsonNull()
        }

    // ── crypto ──────────────────────────────────────────────────────────

    private fun handleCrypto(
        method: String,
        args: JsonArray,
    ): String =
        when (method) {
            "md5" -> {
                val digest = MessageDigest.getInstance("MD5").digest(args.str(0).toByteArray(Charsets.UTF_8))
                JsonPrimitive(digest.joinToString("") { "%02x".format(it) }).toString()
            }
            "aesEcbPkcs5EncryptBase64" -> aesEncrypt(args.str(0), args.str(1), toHex = false)
            "aesEcbPkcs5EncryptHex" -> aesEncrypt(args.str(0), args.str(1), toHex = true)
            "aesEcbPkcs5DecryptBase64ToText" -> aesDecrypt(args.str(0), args.str(1))
            else -> jsonNull()
        }

    private fun aesEncrypt(
        text: String,
        key: String,
        toHex: Boolean,
    ): String {
        val cipher = Cipher.getInstance("AES/ECB/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(padKey(key), "AES"))
        val encrypted = cipher.doFinal(text.toByteArray(Charsets.UTF_8))
        val encoded =
            if (toHex) {
                encrypted.joinToString("") { "%02X".format(it) }
            } else {
                Base64.encodeToString(encrypted, Base64.NO_WRAP)
            }
        return JsonPrimitive(encoded).toString()
    }

    private fun aesDecrypt(
        base64Text: String,
        key: String,
    ): String {
        val cipher = Cipher.getInstance("AES/ECB/PKCS5Padding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(padKey(key), "AES"))
        val decrypted = cipher.doFinal(Base64.decode(base64Text, Base64.DEFAULT))
        return JsonPrimitive(String(decrypted, Charsets.UTF_8)).toString()
    }

    /** AES 要求 16/24/32 字节密钥，不足补零、超出截断 */
    private fun padKey(key: String): ByteArray {
        val raw = key.toByteArray(Charsets.UTF_8)
        val size =
            when {
                raw.size <= 16 -> 16
                raw.size <= 24 -> 24
                else -> 32
            }
        return raw.copyOf(size)
    }

    // ── base64 ──────────────────────────────────────────────────────────

    private fun handleBase64(
        method: String,
        args: JsonArray,
    ): String =
        when (method) {
            "encodeText" ->
                JsonPrimitive(Base64.encodeToString(args.str(0).toByteArray(Charsets.UTF_8), Base64.NO_WRAP)).toString()
            "decodeText" ->
                JsonPrimitive(String(Base64.decode(args.str(0), Base64.DEFAULT), Charsets.UTF_8)).toString()
            "encodeBytes" ->
                JsonPrimitive(Base64.encodeToString(args.bytes(0), Base64.NO_WRAP)).toString()
            "decodeBytes" -> args.str(0).let { JsonArray(Base64.decode(it, Base64.DEFAULT).toJsonInts()) }.toString()
            "encodeUrlText" ->
                JsonPrimitive(
                    Base64.encodeToString(
                        args.str(0).toByteArray(Charsets.UTF_8),
                        Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING,
                    ),
                ).toString()
            "decodeUrlText" ->
                JsonPrimitive(
                    String(Base64.decode(args.str(0), Base64.URL_SAFE or Base64.NO_PADDING), Charsets.UTF_8),
                ).toString()
            "encodeUrlBytes" ->
                JsonPrimitive(Base64.encodeToString(args.bytes(0), Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)).toString()
            "decodeUrlBytes" ->
                JsonArray(Base64.decode(args.str(0), Base64.URL_SAFE or Base64.NO_PADDING).toJsonInts()).toString()
            "toUrl" ->
                JsonPrimitive(
                    args
                        .str(0)
                        .replace('+', '-')
                        .replace('/', '_')
                        .trimEnd('='),
                ).toString()
            "fromUrl" -> {
                val padded = args.str(0).replace('-', '+').replace('_', '/')
                JsonPrimitive(padded + "=".repeat((4 - padded.length % 4) % 4)).toString()
            }
            "dropBytes" -> {
                val decoded = Base64.decode(args.str(0), Base64.DEFAULT)
                val count = args.int(1, 0).coerceIn(0, decoded.size)
                JsonPrimitive(Base64.encodeToString(decoded.copyOfRange(count, decoded.size), Base64.NO_WRAP)).toString()
            }
            else -> jsonNull()
        }

    // ── bytes ───────────────────────────────────────────────────────────

    private fun handleBytes(
        method: String,
        args: JsonArray,
    ): String =
        when (method) {
            "xor" -> {
                val source = args.bytes(0)
                val key = args.bytes(1)
                JsonArray(xor(source, key).toJsonInts()).toString()
            }
            "xorBase64" -> {
                val source = Base64.decode(args.str(0), Base64.DEFAULT)
                val key = args.bytes(1)
                JsonPrimitive(Base64.encodeToString(xor(source, key), Base64.NO_WRAP)).toString()
            }
            else -> jsonNull()
        }

    private fun xor(
        source: ByteArray,
        key: ByteArray,
    ): ByteArray {
        if (key.isEmpty()) return source
        return ByteArray(source.size) { index -> (source[index].toInt() xor key[index % key.size].toInt()).toByte() }
    }

    // ── compression ─────────────────────────────────────────────────────

    private fun handleCompression(
        method: String,
        args: JsonArray,
    ): String =
        when (method) {
            "inflateBytesToText" -> JsonPrimitive(inflate(args.bytes(0))).toString()
            "inflateBase64ToText" -> JsonPrimitive(inflate(Base64.decode(args.str(0), Base64.DEFAULT))).toString()
            else -> jsonNull()
        }

    private fun inflate(data: ByteArray): String {
        val inflater = Inflater()
        inflater.setInput(data)
        val out = ByteArrayOutputStream(data.size * 4)
        val buffer = ByteArray(8192)
        try {
            while (!inflater.finished()) {
                val read = inflater.inflate(buffer)
                if (read == 0) {
                    if (inflater.needsInput() || inflater.needsDictionary()) break
                } else {
                    out.write(buffer, 0, read)
                }
            }
        } finally {
            inflater.end()
        }
        return String(out.toByteArray(), Charsets.UTF_8)
    }

    // ── http ────────────────────────────────────────────────────────────

    private fun handleHttp(
        method: String,
        args: JsonArray,
    ): String {
        val url = args.str(0)
        if (url.isBlank()) return jsonNull()
        return when (method) {
            "getText", "postText", "postBytes" -> {
                val response = execute(method, args)
                when (method) {
                    "getText", "postText" -> JsonPrimitive(String(response.bytes, Charsets.UTF_8)).toString()
                    else -> JsonPrimitive(Base64.encodeToString(response.bytes, Base64.NO_WRAP)).toString()
                }
            }
            "get", "post", "getBytes", "postBytesResponse" -> {
                val response = execute(method, args)
                val binary = method == "getBytes" || method == "postBytesResponse"
                buildJsonObject {
                    put("code", response.code)
                    put("message", response.message)
                    put(
                        "headers",
                        buildJsonObject {
                            response.headers.forEach { (name, values) ->
                                put(name, buildJsonArray { values.forEach { add(JsonPrimitive(it)) } })
                            }
                        },
                    )
                    if (binary) {
                        put("body", "")
                        put("bodyBase64", Base64.encodeToString(response.bytes, Base64.NO_WRAP))
                    } else {
                        put("body", String(response.bytes, Charsets.UTF_8))
                        put("bodyBase64", "")
                    }
                }.toString()
            }
            else -> jsonNull()
        }
    }

    private data class HttpResponse(
        val bytes: ByteArray,
        val code: Int,
        val message: String,
        val headers: Map<String, List<String>>,
    )

    private fun execute(
        method: String,
        args: JsonArray,
    ): HttpResponse {
        val url = args.str(0)
        val isPost = method.startsWith("post")
        val bodyIndex = if (isPost) 1 else -1
        val optionsIndex = if (isPost) 2 else 1
        val options = runCatching { args[optionsIndex] }.getOrNull()

        val headers: Map<String, String> =
            options
                ?.let { element ->
                    runCatching {
                        (element as? JsonObject)?.get("headers")?.let { headerElement ->
                            (headerElement as? JsonObject)?.mapValues { (_, v) -> v.jsonPrimitive.content }
                        }
                    }.getOrNull()
                }.orEmpty()

        val connectMs =
            options?.let { readOptionLong(it, "connectTimeoutMs", DEFAULT_CONNECT_TIMEOUT_MS) } ?: DEFAULT_CONNECT_TIMEOUT_MS
        val readMs =
            options?.let { readOptionLong(it, "readTimeoutMs", DEFAULT_READ_TIMEOUT_MS) } ?: DEFAULT_READ_TIMEOUT_MS
        val followRedirects = options?.let { readOptionBool(it, "followRedirects", true) } ?: true
        val contentType = options?.let { readOptionString(it, "contentType") }

        val requestBuilder = Request.Builder().url(url)
        headers.forEach { (name, value) -> requestBuilder.header(name, value) }

        if (isPost) {
            val inlineBody = args.strOrNull(bodyIndex).orEmpty()
            val bodyBase64 = options?.let { readOptionString(it, "bodyBase64") }
            val payload =
                if (!bodyBase64.isNullOrEmpty()) {
                    Base64.decode(bodyBase64, Base64.DEFAULT)
                } else {
                    inlineBody.toByteArray(Charsets.UTF_8)
                }
            requestBuilder.post(payload.toRequestBody(contentType?.toMediaTypeOrNull()))
        }

        val client = clientFor(connectMs, readMs, followRedirects)
        return client.newCall(requestBuilder.build()).execute().use { response ->
            HttpResponse(
                bytes = response.body?.bytes() ?: ByteArray(0),
                code = response.code,
                message = response.message,
                headers = response.headers.names().associateWith { response.headers.values(it) },
            )
        }
    }

    private fun readOptionLong(
        element: JsonElement,
        key: String,
        fallback: Long,
    ): Long =
        runCatching {
            (element as? JsonObject)
                ?.get(key)
                ?.jsonPrimitive
                ?.content
                ?.toLongOrNull()
        }.getOrNull() ?: fallback

    private fun readOptionBool(
        element: JsonElement,
        key: String,
        fallback: Boolean,
    ): Boolean =
        runCatching {
            (element as? JsonObject)
                ?.get(key)
                ?.jsonPrimitive
                ?.content
                ?.toBooleanStrictOrNull()
        }.getOrNull() ?: fallback

    private fun readOptionString(
        element: JsonElement,
        key: String,
    ): String? =
        runCatching {
            (element as? JsonObject)?.get(key)?.jsonPrimitive?.content
        }.getOrNull()

    // ── 工具 ────────────────────────────────────────────────────────────

    private fun JsonArray.str(index: Int): String = runCatching { get(index).jsonPrimitive.content }.getOrDefault("")

    private fun JsonArray.strOrNull(index: Int): String? = runCatching { get(index).jsonPrimitive.content }.getOrNull()

    private fun JsonArray.int(
        index: Int,
        fallback: Int,
    ): Int = runCatching { get(index).jsonPrimitive.content.toInt() }.getOrDefault(fallback)

    private fun JsonArray.long(
        index: Int,
        fallback: Long,
    ): Long = runCatching { get(index).jsonPrimitive.content.toLong() }.getOrDefault(fallback)

    /** 字节数组在 JSON 里用 0–255 的整数表示 */
    private fun JsonArray.bytes(index: Int): ByteArray =
        runCatching {
            get(index)
                .jsonArray
                .map {
                    it.jsonPrimitive.content
                        .toInt()
                        .toByte()
                }.toByteArray()
        }.getOrDefault(ByteArray(0))

    private fun ByteArray.toJsonInts(): List<JsonPrimitive> = map { JsonPrimitive(it.toInt() and 0xFF) }

    private fun jsonNull(): String = "null"

    private data class CacheEntry(
        val value: String,
        val expiresAt: Long,
    ) {
        fun isExpired(): Boolean = expiresAt > 0 && System.currentTimeMillis() > expiresAt
    }

    private companion object {
        const val TAG = "PluginHostApi"

        const val APP_NAME = "SPICa Music"

        const val DEFAULT_CONNECT_TIMEOUT_MS = 8_000L

        const val DEFAULT_READ_TIMEOUT_MS = 12_000L

        val SUPPORTED_HOST_APIS =
            listOf(
                "app.info",
                "app.userAgent",
                "runtime.info",
                "cache.get",
                "cache.set",
                "cache.remove",
                "cache.clear",
                "crypto.md5",
                "crypto.aesEcbPkcs5EncryptBase64",
                "crypto.aesEcbPkcs5EncryptHex",
                "crypto.aesEcbPkcs5DecryptBase64ToText",
                "base64.encodeText",
                "base64.decodeText",
                "base64.encodeBytes",
                "base64.decodeBytes",
                "base64.encodeUrlText",
                "base64.decodeUrlText",
                "base64.encodeUrlBytes",
                "base64.decodeUrlBytes",
                "base64.toUrl",
                "base64.fromUrl",
                "base64.dropBytes",
                "bytes.xor",
                "bytes.xorBase64",
                "compression.inflateBytesToText",
                "compression.inflateBase64ToText",
                "http.getText",
                "http.postText",
                "http.postBytes",
                "http.get",
                "http.post",
                "http.getBytes",
                "http.postBytesResponse",
                "xml.getRootAttributes",
                "xml.findElements",
                "xml.replaceChildrenByAttr",
                "xml.removeElements",
                "log.debug",
                "log.warn",
                "log.error",
            )
    }
}
