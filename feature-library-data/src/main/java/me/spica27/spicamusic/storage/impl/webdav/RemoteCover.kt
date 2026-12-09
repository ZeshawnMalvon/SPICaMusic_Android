package me.spica27.spicamusic.storage.impl.webdav

import java.security.MessageDigest

/**
 * 远端音频**内嵌封面**抽取：按 HTTP Range 只读标签所在的区段，绝不下载整首歌。
 *
 * 目录里没有 cover.jpg 一类图片（封面全内嵌在音频文件里）是另一类常见曲库组织，
 * 目录图映射查不到时走这里：
 *  · MP3  —— 先取 12 字节读 ID3v2 头里的标签长度，再取这一段；
 *  · FLAC —— 先取 64KB 走到 metadata block 头，PICTURE 块按长度精确取；
 *  · M4A  —— 先取头部（faststart 的 moov 在前），没找到再取尾部找 covr；
 *  · 通用 —— 拿到的字节里直接扫 JPEG/PNG 的起止标记：图片本体在各容器里都是
 *    "前面几个字节长度/描述 + 裸字节连续存放"，扫描比写三套容器解析更省事。
 *
 * 调用方必须能区分「网络没通」和「网络通了但没图」：前者下次还该重试，
 * 后者是钉死的结论。混成同一个 null 会把整个曲库的封面在一次抖动后永久拉黑。
 */
internal object RemoteCover {

    class CoverResult(val bytes: ByteArray?, val networkOk: Boolean)

    /** 头部探测区：足够覆盖 FLAC 的 PICTURE 块头与 MP4 的 faststart moov 前段。 */
    private const val HEAD_BYTES = 64 * 1024

    /** 粗扫区：容器认不出来时的兜底。内嵌图常排在若干文本帧之后，64KB 会漏。 */
    private const val BULK_BYTES = 512 * 1024

    /** MP4 的 moov 常在文件尾，取这一截找 covr。 */
    private const val TAIL_BYTES = 768 * 1024

    /** ID3v2 标签体积上限。见过 2MB+ 的（多张内嵌图），超过就当没有。 */
    private const val MAX_TAG = 6 * 1024 * 1024

    /** 抽取并发上限：列表滚动时几十个格子同时进来，不设闸会把服务器锤出 429。 */
    private val gate = java.util.concurrent.Semaphore(3)

    private val urlLocks = java.util.concurrent.ConcurrentHashMap<String, Any>()

    /**
     * 从远端音频里抠内嵌封面。同一首歌的多个并发请求按 URL 收口，
     * 抽取本身限流 3 路并发。
     */
    suspend fun coverEx(cfg: WebDavStore.Config, audioUrl: String): CoverResult {
        val lock = urlLocks.getOrPut(audioUrl) { Any() }
        return kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            synchronized(lock) {
                gate.acquire()
                try {
                    coverExInner(cfg, audioUrl)
                } finally {
                    gate.release()
                }
            }
        }
    }

    private fun coverExInner(cfg: WebDavStore.Config, audioUrl: String): CoverResult = runCatching {
        val head = WebDavHttp.getRange(cfg, audioUrl, 0, 12)
            ?: return CoverResult(null, false)

        // 从这里往下，网络层已经证明是通的
        fun none() = CoverResult(null, true)

        // 1) MP3/带 ID3 头的其它格式：标签长度写在头里，一次精确取
        var tagHandled = false
        if (head.size >= 10 && ascii(head, 0, 3) == "ID3") {
            val tagLen = syncsafe(head, 6)
            if (tagLen in 16..MAX_TAG) {
                tagHandled = true
                val want = (tagLen + 10).coerceAtMost(MAX_TAG)
                WebDavHttp.getRange(cfg, audioUrl, 0, want)?.let { buf ->
                    scanImage(buf)?.let { return CoverResult(it, true) }
                }
            }
        }

        // 2) FLAC：按 metadata block 走，PICTURE 块精确取
        if (head.size >= 8 && ascii(head, 0, 4) == "fLaC") {
            WebDavHttp.getRange(cfg, audioUrl, 0, HEAD_BYTES)?.let { buf ->
                flacCover(cfg, audioUrl, buf)?.let { return CoverResult(it, true) }
                scanImage(buf)?.let { return CoverResult(it, true) }
            }
        }

        // 3) 其它容器（M4A / WAV / OGG…）：先扫头部，再补 512KB 粗扫
        if (!tagHandled) {
            val headBuf = WebDavHttp.getRange(cfg, audioUrl, 0, HEAD_BYTES)
                ?: return CoverResult(null, false)
            scanImage(headBuf)?.let { return CoverResult(it, true) }
            if (headBuf.size >= HEAD_BYTES) {
                WebDavHttp.getRange(cfg, audioUrl, 0, BULK_BYTES)?.let { b ->
                    scanImage(b)?.let { return CoverResult(it, true) }
                }
            }
        }

        // 4) M4A 非 faststart：moov 在尾部
        if (head.size >= 8 && ascii(head, 4, 4) == "ftyp") {
            val len = WebDavHttp.contentLength(cfg, audioUrl) ?: return none()
            if (len > HEAD_BYTES) {
                val start = (len - TAIL_BYTES).coerceAtLeast(0)
                val tail = WebDavHttp.getRange(
                    cfg, audioUrl, start, (len - start).coerceAtMost(TAIL_BYTES.toLong()).toInt()
                )
                if (tail != null) scanImage(tail)?.let { return CoverResult(it, true) }
            }
        }
        none()
    }.getOrElse { CoverResult(null, false) }

    /** FLAC 元数据块遍历：只认 PICTURE(6)。 */
    private fun flacCover(cfg: WebDavStore.Config, url: String, head: ByteArray): ByteArray? {
        var pos = 4L
        while (pos + 4 <= head.size) {
            val b0 = head[pos.toInt()].toInt() and 0xFF
            val last = (b0 and 0x80) != 0
            val type = b0 and 0x7F
            val len = ((head[pos.toInt() + 1].toInt() and 0xFF) shl 16) or
                    ((head[pos.toInt() + 2].toInt() and 0xFF) shl 8) or
                    (head[pos.toInt() + 3].toInt() and 0xFF)
            if (len < 0) return null
            if (type == 6) {   // PICTURE
                val block = if (pos + 4 + len <= head.size) {
                    head.copyOfRange((pos + 4).toInt(), (pos + 4 + len).toInt())
                } else {
                    WebDavHttp.getRange(cfg, url, pos + 4, len) ?: return null
                }
                parseFlacPicture(block)?.let { return it }
            }
            pos += 4 + len
            if (last) break
            if (pos > 64L * 1024 * 1024) break
        }
        return null
    }

    /** PICTURE 块：[4]type [4]mimeLen mime [4]descLen desc [4]w [4]h [4]depth [4]colors [4]dataLen data */
    private fun parseFlacPicture(b: ByteArray): ByteArray? {
        if (b.size < 32) return null
        var p = 4
        fun u32(): Long {
            if (p + 4 > b.size) return -1
            val v = ((b[p].toLong() and 0xFF) shl 24) or ((b[p + 1].toLong() and 0xFF) shl 16) or
                    ((b[p + 2].toLong() and 0xFF) shl 8) or (b[p + 3].toLong() and 0xFF)
            p += 4
            return v
        }
        val mimeLen = u32()
        if (mimeLen < 0 || p + mimeLen > b.size) return null
        p += mimeLen.toInt()
        val descLen = u32()
        if (descLen < 0 || p + descLen > b.size) return null
        p += descLen.toInt()
        repeat(4) { if (u32() < 0) return null }   // w h depth colors
        val dataLen = u32()
        if (dataLen <= 0 || p + dataLen > b.size) return null
        return b.copyOfRange(p, p + dataLen.toInt())
    }

    /**
     * 在一段字节里找出**最大的一张** JPEG 或 PNG。
     * 取最大而不是第一张：抓轨工具常先放小缩略图再放正面大图。
     */
    private fun scanImage(b: ByteArray): ByteArray? {
        var bestStart = -1
        var bestEnd = -1
        var i = 0
        while (i + 3 < b.size) {
            val end = when {
                b[i] == 0xFF.toByte() && b[i + 1] == 0xD8.toByte() && b[i + 2] == 0xFF.toByte() ->
                    jpegEnd(b, i)
                b[i] == 0x89.toByte() && b[i + 1] == 0x50.toByte() &&
                        b[i + 2] == 0x4E.toByte() && b[i + 3] == 0x47.toByte() -> pngEnd(b, i)
                else -> -1
            }
            if (end > 0) {
                if (end - i > bestEnd - bestStart) {
                    bestStart = i
                    bestEnd = end
                }
                i = end            // 图不会互相嵌套，跳过这一张继续找更大的
            } else {
                i++
            }
        }
        if (bestStart < 0 || bestEnd - bestStart < 1024) return null   // 太小的多半是图标
        return b.copyOfRange(bestStart, bestEnd)
    }

    /** JPEG 结束位置（EOI 之后）。找不到返回 -1。 */
    private fun jpegEnd(b: ByteArray, start: Int): Int {
        var j = start + 3
        while (j + 1 < b.size) {
            if (b[j] == 0xFF.toByte() && b[j + 1] == 0xD9.toByte()) return j + 2
            j++
        }
        return -1
    }

    /** PNG 结束位置（IEND 块的类型 4 字节 + CRC 4 字节之后）。找不到返回 -1。 */
    private fun pngEnd(b: ByteArray, start: Int): Int {
        var j = start + 8
        while (j + 8 <= b.size) {
            if (b[j] == 0x49.toByte() && b[j + 1] == 0x45.toByte() &&
                b[j + 2] == 0x4E.toByte() && b[j + 3] == 0x44.toByte()
            ) {
                return j + 8
            }
            j++
        }
        return -1
    }

    fun ascii(b: ByteArray, from: Int, len: Int): String =
        if (from + len > b.size) "" else String(b, from, len, Charsets.ISO_8859_1)

    /** ID3v2 的长度是 7 位一字节的 "syncsafe" 整数。 */
    private fun syncsafe(b: ByteArray, at: Int): Int {
        if (at + 4 > b.size) return -1
        return ((b[at].toInt() and 0x7F) shl 21) or ((b[at + 1].toInt() and 0x7F) shl 14) or
                ((b[at + 2].toInt() and 0x7F) shl 7) or (b[at + 3].toInt() and 0x7F)
    }

    fun sha1(s: String): String {
        val md = MessageDigest.getInstance("SHA-1")
        val d = md.digest(s.toByteArray(Charsets.UTF_8))
        return d.joinToString("") { "%02x".format(it) }
    }
}
