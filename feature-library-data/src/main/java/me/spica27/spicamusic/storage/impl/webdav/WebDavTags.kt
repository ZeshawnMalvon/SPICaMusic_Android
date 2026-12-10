package me.spica27.spicamusic.storage.impl.webdav

import android.content.Context
import android.os.ParcelFileDescriptor
import com.kyant.taglib.TagLib
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.spica27.spicamusic.storage.impl.remote.ReplayGainTags
import timber.log.Timber
import java.io.File

/**
 * 远端音频的**内嵌歌词**（标签里的 `LYRICS` / `UNSYNCEDLYRICS` / `USLT`）。
 *
 * 与 [WebDavLyrics] 分工：那边读同目录的 `.lrc`，这边读文件标签里的歌词。
 * 曲库里内嵌歌词很常见（foobar / mp3tag 能一键写入），而远端没法像本地那样
 * 开 fd 让 TagLib 慢慢读，只能把「标签所在的那一段」Range 下来、写成临时
 * 文件再交给 TagLib 解析。
 *
 * 成本控制沿用 [ReplayGainTags] 那一套：先取 128KB；若开头是 ID3v2 且声明
 * 的标签更长，按声明长度补取一次（封顶 2MB，含大封面的 MP3 常见）。
 * FLAC 的 VORBIS_COMMENT、MP4 的 faststart moov 都在文件开头，128KB 够用；
 * moov 挪到文件尾的 MP4 读不到，属于可接受的损失（这类文件连封面都读不出）。
 */
object WebDavTags {
    private const val SNIFF_BYTES = 128 * 1024
    private const val MAX_TAG_BYTES = 2 * 1024 * 1024

    /** TagLib propertyMap 里可能承载歌词的键，大写；按优先级排列（与本地路径一致）。 */
    private val LYRIC_KEYS = listOf("LYRICS", "UNSYNCEDLYRICS", "USLT")

    /**
     * 读远端文件里的内嵌歌词。
     * @return 歌词原文；没有内嵌歌词或读取失败返回 null
     */
    suspend fun readLyrics(c: Context, cfg: WebDavStore.Config, songUrl: String): String? =
        withContext(Dispatchers.IO) {
            val bytes = tagBytes(cfg, songUrl) ?: return@withContext null
            if (bytes.isEmpty()) return@withContext null
            val tmp =
                runCatching {
                    File.createTempFile("wdtag", ".bin", c.cacheDir)
                        .also { it.writeBytes(bytes) }
                }.getOrNull() ?: return@withContext null
            try {
                readFromFile(tmp)
            } finally {
                runCatching { tmp.delete() }
            }
        }

    /** 标签所在的那段字节：先 128KB，ID3v2 声明更长就按声明长度补取一次。 */
    private fun tagBytes(cfg: WebDavStore.Config, url: String): ByteArray? {
        val head = WebDavHttp.getRange(cfg, url, 0, SNIFF_BYTES) ?: return null
        val tagLength = ReplayGainTags.id3TagLength(head)
        if (tagLength <= head.size || tagLength > MAX_TAG_BYTES) return head
        return WebDavHttp.getRange(cfg, url, 0, tagLength) ?: head
    }

    private fun readFromFile(file: File): String? =
        runCatching {
            val pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            // detachFd() 把 fd 所有权转给 TagLib，由它读完关闭（与本地内嵌路径同一范式）
            val fd = pfd.use { it.detachFd() }
            val map = TagLib.getMetadata(fd = fd, readPictures = false)?.propertyMap
                ?: return null
            LYRIC_KEYS
                .asSequence()
                .mapNotNull { key ->
                    map[key]
                        ?.firstOrNull()
                        ?.takeIf { it.isNotBlank() }
                }.firstOrNull()
        }.onFailure {
            Timber.tag("WebDav").d(it, "读内嵌歌词失败：%s", file.name)
        }.getOrNull()
}
