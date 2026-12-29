package com.nuvio.tv.core.player

import android.content.Context
import com.nuvio.tv.domain.model.Subtitle
import com.nuvio.tv.ui.screens.player.PlayerSubtitleUtils
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.ResponseBody.Companion.toResponseBody
import java.io.File
import java.net.URI
import java.security.MessageDigest

@Serializable
internal data class ImportedSubtitle(
    /** Movie or episode the file was sent for. */
    val itemId: String,
    val fileName: String,
    val displayName: String,
    val language: String
)

/** Subtitle files the user sent from a phone, kept on this TV with the movie or episode they belong to. */
internal class ImportedSubtitles private constructor(private val dir: File) {
    private val json = Json { ignoreUnknownKeys = true }

    @Synchronized
    fun forItem(itemId: String, sourceName: String): List<Subtitle> =
        load().filter { it.itemId == itemId }.map { it.toSubtitle(sourceName) }

    /** Stores a text or zipped subtitle for [itemId]; fails when it holds no subtitles. */
    @Synchronized
    fun import(itemId: String, name: String, bytes: ByteArray, sourceName: String): Subtitle {
        require(bytes.size in 1..MAX_BYTES)
        val language = subtitleLanguageFromFileName(name)
        val text = SubtitleDownloadBody.decode(
            body = bytes.toResponseBody(),
            languageHint = language.takeIf { it != "und" },
            maxBytes = MAX_BYTES
        )
        val extension = requireNotNull(subtitleFileExtension(text))
        val hash = MessageDigest.getInstance("SHA-256")
            .digest("$itemId|$name|$text".encodeToByteArray())
            .take(8)
            .joinToString("") { "%02x".format(it) }
        val entry = ImportedSubtitle(
            itemId = itemId,
            fileName = "sub-$hash.$extension",
            displayName = name.substringBeforeLast('.').take(120).ifBlank { name },
            language = language
        )
        write(entry.fileName, text)
        val all = listOf(entry) + load().filterNot { it.fileName == entry.fileName }
        all.drop(MAX_FILES).forEach { File(dir, it.fileName).delete() }
        write(INDEX, json.encodeToString(all.take(MAX_FILES)))
        return entry.toSubtitle(sourceName)
    }

    private fun load(): List<ImportedSubtitle> = runCatching {
        json.decodeFromString<List<ImportedSubtitle>>(File(dir, INDEX).readText())
            .filter { FILE_NAME.matches(it.fileName) && File(dir, it.fileName).isFile }
    }.getOrDefault(emptyList())

    private fun write(name: String, text: String) {
        dir.mkdirs()
        val temporary = File(dir, "$name.tmp")
        temporary.writeText(text)
        check(temporary.renameTo(File(dir, name)))
    }

    private fun ImportedSubtitle.toSubtitle(sourceName: String) = Subtitle(
        id = ID_PREFIX + fileName,
        url = "file://" + File(dir, fileName).absolutePath,
        lang = language,
        addonName = sourceName,
        addonLogo = null,
        label = displayName
    )

    companion object {
        const val MAX_BYTES = 5 * 1024 * 1024
        private const val MAX_FILES = 200
        private const val INDEX = "imported.json"
        private const val ID_PREFIX = "imported:"
        private val FILE_NAME = Regex("sub-[a-f0-9]{16}\\.(srt|vtt|ass)")

        @Volatile
        private var instance: ImportedSubtitles? = null

        fun get(context: Context): ImportedSubtitles = instance ?: synchronized(this) {
            instance ?: ImportedSubtitles(File(context.applicationContext.filesDir, "imported-subtitles"))
                .also { instance = it }
        }

        fun isImported(subtitle: Subtitle): Boolean = subtitle.id.startsWith(ID_PREFIX)

        /** Text of a stored file; null for any address that isn't one. */
        fun textFor(url: String): String? {
            if (!url.startsWith("file:") || !FILE_NAME.matches(url.substringAfterLast('/'))) return null
            return File(URI(url)).readText()
        }
    }
}

/** The format the text really is in, whatever the file was called; null when it holds no subtitles. */
internal fun subtitleFileExtension(text: String): String? = when {
    text.trimStart('\uFEFF', ' ', '\r', '\n').startsWith("WEBVTT") -> "vtt"
    text.contains("[Events]", ignoreCase = true) && text.contains("Dialogue:", ignoreCase = true) -> "ass"
    SUBTITLE_TIME_LINE.containsMatchIn(text) -> "srt"
    else -> null
}

private val SUBTITLE_TIME_LINE = Regex("""\d{1,2}:\d{2}:\d{2}[,.]\d{1,3}\s*-->\s*\d{1,2}:\d{2}:\d{2}""")

/** Language written at the end of the name, as in "Movie.2024.en.srt" or "Movie [Hindi].srt"; "und" without one. */
internal fun subtitleLanguageFromFileName(name: String): String {
    val words = name.substringBeforeLast('.')
        .split('.', '_', '-', ' ', '(', ')', '[', ']')
        .filter { it.isNotBlank() }
        .map { it.lowercase() }
        .dropLastWhile { it in SUBTITLE_NAME_TAGS }
    fun languageAt(fromEnd: Int): String? = words.drop(1).asReversed().getOrNull(fromEnd)
        ?.let(PlayerSubtitleUtils::normalizeLanguageCode)
        ?.takeIf { it.substringBefore('-') in ISO_LANGUAGES }
    // "hi" is Hindi, except after a language, where it means hearing impaired: "Movie.en.hi.srt".
    return (if (words.lastOrNull() == "hi") languageAt(1) else null) ?: languageAt(0) ?: "und"
}

private val ISO_LANGUAGES: Set<String> = java.util.Locale.getISOLanguages().toSet()

private val SUBTITLE_NAME_TAGS = setOf("sdh", "cc", "forced", "full", "sub", "subs", "subtitle", "subtitles", "utf8", "utf")
