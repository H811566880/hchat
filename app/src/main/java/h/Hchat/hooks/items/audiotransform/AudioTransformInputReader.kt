package h.Hchat.hooks.items.audiotransform

import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import java.io.File
import java.io.InputStream
import java.util.Locale

/** Reads a provider document once, then validates both its metadata and its actual container bytes. */
internal object AudioTransformInputReader {
    private const val SNIFF_BYTES = 32
    private val supportedExtensions = setOf("mp3", "mp4", "m4a")
    internal val pickerMimes = listOf(
        "audio/mpeg", "audio/mp3", "audio/x-mp3",
        "video/mp4", "audio/mp4", "audio/x-m4a", "audio/m4a", "application/mp4"
    )
    private val supportedMimes = pickerMimes.toSet()
    private val genericMimes = setOf("application/octet-stream", "binary/octet-stream")
    private val mp4Brands = setOf(
        "isom", "iso2", "iso5", "iso6", "mp41", "mp42", "mp71", "avc1",
        "M4V ", "M4A ", "M4VH", "M4VP", "MSNV", "dash"
    )

    fun copy(
        resolver: ContentResolver,
        uri: Uri,
        directory: File,
        maxBytes: Long,
        checkCancelled: () -> Unit = {}
    ): File {
        checkCancelled()
        val displayName = runCatching {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0)?.takeIf(String::isNotBlank) else null
            }
        }.onFailure { ShortcutDiagnostics.error("picker.display-name", it) }.getOrNull()
        val mime = runCatching { resolver.getType(uri) }
            .onFailure { ShortcutDiagnostics.error("picker.mime-type", it) }.getOrNull()
        val stream = resolver.openInputStream(uri) ?: throw IllegalArgumentException("系统无法读取所选文件")
        var destination: File? = null
        try {
            stream.use { input ->
                val prefix = readPrefix(input, checkCancelled)
                val extension = classify(displayName, uri.lastPathSegment, mime, prefix)
                val output = File(directory, "input.$extension")
                destination = output
                output.outputStream().use { sink ->
                    var total = prefix.size.toLong()
                    require(total <= maxBytes) { "文件超过 100 MiB 限制" }
                    sink.write(prefix)
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        checkCancelled()
                        val count = input.read(buffer)
                        if (count < 0) break
                        if (count == 0) continue
                        total += count
                        require(total <= maxBytes) { "文件超过 100 MiB 限制" }
                        sink.write(buffer, 0, count)
                    }
                    checkCancelled()
                    require(total > 0L) { "文件为空" }
                }
                return output
            }
        } catch (error: Throwable) {
            destination?.delete()
            throw error
        }
    }

    internal fun classify(displayName: String?, uriSegment: String?, mimeType: String?, prefix: ByteArray): String {
        val name = displayName?.takeIf(String::isNotBlank) ?: uriSegment.orEmpty()
        val basename = name.substringAfterLast('/').substringAfterLast('\\')
        val suffix = basename.substringAfterLast('.', "").lowercase(Locale.ROOT).takeIf(String::isNotEmpty)
        val mime = mimeType?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT)?.takeIf(String::isNotEmpty)
        val extension = when {
            isMp3(prefix) -> "mp3"
            isMp4(prefix) -> "mp4"
            else -> null
        }
        require(extension != null) { "文件签名不是可识别的 MP3 或 MP4/M4A 内容" }
        require(suffix == null || suffix in supportedExtensions) { "文件扩展名不受支持" }
        require(suffix == null || suffix == extension || (extension == "mp4" && suffix == "m4a")) {
            "文件扩展名与实际内容不一致"
        }
        require(mime == null || mime in genericMimes || mime in supportedMimes) { "文件类型不受支持（${mime.orEmpty()}）" }
        val mimeMatches = when (extension) {
            "mp3" -> mime == null || mime in genericMimes || mime in setOf("audio/mpeg", "audio/mp3", "audio/x-mp3")
            else -> mime == null || mime in genericMimes || mime in setOf(
                "video/mp4", "audio/mp4", "audio/x-m4a", "audio/m4a", "application/mp4"
            )
        }
        require(mimeMatches) { "文件 MIME 类型与实际内容不一致" }
        return if (extension == "mp4" && suffix == "m4a") "m4a" else extension
    }

    private fun readPrefix(input: InputStream, checkCancelled: () -> Unit): ByteArray {
        val bytes = ByteArray(SNIFF_BYTES)
        var size = 0
        while (size < bytes.size) {
            checkCancelled()
            val count = input.read(bytes, size, bytes.size - size)
            if (count < 0) break
            if (count == 0) {
                val one = input.read()
                if (one < 0) break
                bytes[size++] = one.toByte()
            } else size += count
        }
        return bytes.copyOf(size)
    }

    private fun isMp3(bytes: ByteArray): Boolean {
        if (bytes.size >= 3 && bytes[0] == 'I'.code.toByte() && bytes[1] == 'D'.code.toByte() &&
            bytes[2] == '3'.code.toByte()) return true
        if (bytes.size < 4) return false
        val first = bytes[0].toInt() and 0xff
        val second = bytes[1].toInt() and 0xff
        val third = bytes[2].toInt() and 0xff
        return first == 0xff && second and 0xe0 == 0xe0 &&
            ((second shr 1) and 0x3) != 0 && ((third shr 4) and 0xf) in 1..14 &&
            ((third shr 2) and 0x3) != 3
    }

    private fun isMp4(bytes: ByteArray): Boolean {
        if (bytes.size < 12 || ascii(bytes, 4, 4) != "ftyp") return false
        val boxSize = ((bytes[0].toLong() and 0xff) shl 24) or ((bytes[1].toLong() and 0xff) shl 16) or
            ((bytes[2].toLong() and 0xff) shl 8) or (bytes[3].toLong() and 0xff)
        if (boxSize != 0L && boxSize < 16L) return false
        return ascii(bytes, 8, 4) in mp4Brands
    }

    private fun ascii(bytes: ByteArray, start: Int, length: Int): String =
        if (start < 0 || start + length > bytes.size) "" else
            String(bytes, start, length, Charsets.US_ASCII)
}
