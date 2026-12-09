package me.spica27.spicamusic.storage.impl.tag

import android.content.ContentResolver
import android.net.Uri
import com.kyant.taglib.Picture
import com.kyant.taglib.TagLib
import timber.log.Timber
import java.io.IOException

/**
 * 打开可写描述符时被系统拒绝。
 *
 * Android 10 起应用只能自由修改自己创建的文件，曲库里的音频多由文件管理器 / U 盘写入，
 * 因此写标签前需要用户在系统弹窗里授权。UI 层捕获本异常后调用
 * [android.provider.MediaStore.createWriteRequest] 拉起重试。
 */
class TagWritePermissionRequiredException(
    val uri: Uri,
    cause: Throwable? = null,
) : SecurityException("没有写入权限: $uri", cause)

/** TagLib 属性表的键名。与 [me.spica27.spicamusic.storage.impl.index.TagParser] 读取时使用的键保持一致。 */
object TagKeys {
    const val TITLE = "TITLE"
    const val ARTIST = "ARTIST"
    const val ALBUM = "ALBUM"
    const val ALBUM_ARTIST = "ALBUMARTIST"
    const val COMPOSER = "COMPOSER"
    const val LYRICIST = "LYRICIST"
    const val DATE = "DATE"
    const val TRACK_NUMBER = "TRACKNUMBER"
    const val DISC_NUMBER = "DISCNUMBER"
    const val COMPILATION = "COMPILATION"
    const val GENRE = "GENRE"
    const val COMMENT = "COMMENT"
    const val LYRICS = "LYRICS"
}

/**
 * 写入音频文件的标签与封面。
 *
 * [writeProperties] 采用**合并语义**：只传需要改变的键，未传的键保持原样；
 * 值为空列表表示删除该标签。原生侧自己读取现有属性表再合并，避免把二进制字段
 * （如 FLAC 的图片块）经 JNI 往返一次导致损坏。
 *
 * fd 归属：与 [me.spica27.spicamusic.storage.impl.scanner.TagExtractor] 保持一致——
 * `dup()` 之后 `detachFd()` 把描述符交给 TagLib，由原生层在使用完毕后释放。
 * 应用一侧不再持有句柄，因此不能也不该重复关闭（`Os.close` 只接受 FileDescriptor，
 * 拿不到裸 fd）。
 */
class AudioTagWriter(
    private val resolver: ContentResolver,
) {
    /**
     * @param updates 键见 [TagKeys]；空列表表示删除
     * @return 是否写入成功（格式不支持或文件只读时返回 false）
     */
    fun writeProperties(
        uri: Uri,
        updates: Map<String, List<String>>,
    ): Boolean {
        if (updates.isEmpty()) return true
        val payload = HashMap<String, Array<String>>(updates.size)
        updates.forEach { (key, values) ->
            // 空串与空列表在原生侧都会 erase，这里统一成空数组
            payload[key] = values.filter { it.isNotBlank() }.toTypedArray()
        }
        return withWritableFd(uri) { fd ->
            TagLib.savePropertyMap(fd, payload)
        }
    }

    /**
     * 替换封面。[cover] 为 null 时清除全部封面，其余类型的插图保留。
     */
    fun writeCover(
        uri: Uri,
        cover: ByteArray?,
        mimeType: String = DEFAULT_COVER_MIME,
    ): Boolean =
        withWritableFd(uri) { fd ->
            val existing =
                runCatching { TagLib.getPictures(fd).filter { !it.isFrontCover() } }
                    .onFailure { Timber.tag(TAG).w(it, "读取现有插图失败: $uri") }
                    .getOrDefault(emptyList())
            val pictures =
                if (cover == null) {
                    existing
                } else {
                    existing + Picture(data = cover, description = "", pictureType = FRONT_COVER, mimeType = mimeType)
                }
            TagLib.savePictures(fd, pictures.toTypedArray())
        }

    /** 读取当前封面；没有封面或读取失败返回 null */
    fun readCover(uri: Uri): ByteArray? =
        runCatching {
            resolver.openFileDescriptor(uri, "r")?.use { pfd ->
                val fd = pfd.dup().detachFd()
                TagLib.getPictures(fd).firstOrNull { it.isFrontCover() }?.data
            }
        }.onFailure { Timber.tag(TAG).w(it, "读取封面失败: $uri") }.getOrNull()

    /**
     * 以读写模式打开文件并把描述符交给 [block]。
     *
     * 没有权限时抛 [TagWritePermissionRequiredException]，交给 UI 去申请授权。
     */
    private inline fun <T> withWritableFd(
        uri: Uri,
        block: (Int) -> T,
    ): T {
        val pfd =
            try {
                resolver.openFileDescriptor(uri, "rw")
            } catch (e: SecurityException) {
                throw TagWritePermissionRequiredException(uri, e)
            } catch (e: IllegalArgumentException) {
                // 少数 Provider 不接受 "rw"，退一步试试只写
                try {
                    resolver.openFileDescriptor(uri, "w")
                } catch (retry: SecurityException) {
                    throw TagWritePermissionRequiredException(uri, retry)
                }
            } ?: throw IOException("无法打开文件: $uri")
        return pfd.use { descriptor ->
            val fd = descriptor.dup().detachFd()
            block(fd)
        }
    }

    private fun Picture.isFrontCover(): Boolean =
        pictureType.equals(FRONT_COVER, ignoreCase = true) ||
            pictureType.equals("Cover (front)", ignoreCase = true)

    private companion object {
        const val TAG = "AudioTagWriter"

        /** TagLib 中前置封面的类型名 */
        const val FRONT_COVER = "Front Cover"

        const val DEFAULT_COVER_MIME = "image/jpeg"
    }
}
