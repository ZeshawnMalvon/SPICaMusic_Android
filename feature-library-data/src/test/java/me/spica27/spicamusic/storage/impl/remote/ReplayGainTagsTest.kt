package me.spica27.spicamusic.storage.impl.remote

import me.spica27.spicamusic.storage.impl.index.TagParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 参考响度的两条入口：本地走 TagLib 的 propertyMap（[TagParser]），
 * 远端走字节嗅探（[ReplayGainTags]）。两条路必须换算出同一个 LUFS。
 */
class ReplayGainTagsTest {
    private val eps = 0.01f

    @Test
    fun `track gain wins over album gain`() {
        val tags =
            TagParser.parse(
                mapOf(
                    "REPLAYGAIN_TRACK_GAIN" to listOf("-6.53 dB"),
                    "REPLAYGAIN_ALBUM_GAIN" to listOf("-8.00 dB"),
                ),
            )
        // lufs = -18 - (-6.53)
        assertEquals(-11.47f, tags.lufs!!, eps)
    }

    @Test
    fun `album gain is used when track gain is absent`() {
        val tags = TagParser.parse(mapOf("REPLAYGAIN_ALBUM_GAIN" to listOf("+2.10 dB")))
        assertEquals(-20.10f, tags.lufs!!, eps)
    }

    @Test
    fun `explicit lufs tag wins`() {
        val tags =
            TagParser.parse(
                mapOf(
                    "REPLAYGAIN_TRACK_GAIN" to listOf("-6.53 dB"),
                    "REPLAYGAIN_TRACK_LUFS" to listOf("-9.80"),
                ),
            )
        assertEquals(-9.80f, tags.lufs!!, eps)
    }

    @Test
    fun `no gain tag means unknown`() {
        assertNull(TagParser.parse(mapOf("TITLE" to listOf("Song"))).lufs)
        assertNull(TagParser.parseGainDb(""))
        assertNull(TagParser.parseGainDb("dB"))
        // 越界值不可信：宁可当作没有
        assertNull(TagParser.parseGainDb("-120 dB"))
    }

    @Test
    fun `value is clamped into the range the dsp accepts`() {
        // 极吵的母带：gain -15 → -3 LUFS，DSP 只接受 -70..-5
        assertEquals(-5f, TagParser.referenceLufs("-15 dB", null)!!, eps)
        // 极安静的素材：gain +30 → -48 LUFS，仍在范围内
        assertEquals(-48f, TagParser.referenceLufs("+30 dB", null)!!, eps)
    }

    @Test
    fun `vorbis comment style bytes are recognised`() {
        val bytes = "fLaC....REPLAYGAIN_TRACK_GAIN=-7.25 dB....".toByteArray(Charsets.ISO_8859_1)
        assertEquals(-10.75f, ReplayGainTags.lufsFrom(bytes)!!, eps)
    }

    @Test
    fun `utf16 id3 description is recognised`() {
        // mp3tag 写 TXXX 描述时常用 UTF-16LE：每个 ASCII 字符后面跟一个 0x00
        val text = "TXXX\u0000REPLAYGAIN_TRACK_GAIN\u0000-4.00 dB"
        val bytes = text.toByteArray(Charsets.ISO_8859_1)
        assertEquals(-14.00f, ReplayGainTags.lufsFrom(bytes)!!, eps)
    }

    @Test
    fun `bytes without the tag or without a unit are ignored`() {
        assertNull(ReplayGainTags.lufsFrom("just some audio".toByteArray()))
        // 有名字但没有 dB 单位：可能是别的字段，不能当增益
        assertNull(ReplayGainTags.lufsFrom("REPLAYGAIN_TRACK_GAIN 6.53".toByteArray()))
        assertNull(ReplayGainTags.lufsFrom(ByteArray(0)))
    }

    @Test
    fun `id3 tag length is read from the syncsafe header`() {
        val header = ByteArray(10)
        header[0] = 'I'.code.toByte()
        header[1] = 'D'.code.toByte()
        header[2] = '3'.code.toByte()
        header[3] = 4
        // 0x00 0x00 0x02 0x01 = 257，加 10 字节头
        header[8] = 2
        header[9] = 1
        assertEquals(267, ReplayGainTags.id3TagLength(header))
        assertEquals(0, ReplayGainTags.id3TagLength("fLaC....".toByteArray()))
    }
}
