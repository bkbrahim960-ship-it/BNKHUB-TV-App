// Adapted from VyseTV (GPL-3.0, github.com/ayman700-UX/VyseTV @ 26f7b66).
package com.nuvio.tv.ui.screens.player

import android.net.Uri
import android.util.Log
import androidx.media3.common.C
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.SeekPoint
import androidx.media3.extractor.SniffFailure
import androidx.media3.extractor.text.SubtitleParser

/**
 * Makes an MKV with no seek index (Cues) seekable: a seek jumps to the proportional byte
 * position and resumes at the next Cluster. The landing time is approximate.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class CuelessMkvExtractorsFactory(private val delegate: ExtractorsFactory) : ExtractorsFactory {
    override fun createExtractors(): Array<Extractor> = wrap(delegate.createExtractors())

    override fun createExtractors(uri: Uri, responseHeaders: Map<String, List<String>>): Array<Extractor> =
        wrap(delegate.createExtractors(uri, responseHeaders))

    override fun setSubtitleParserFactory(subtitleParserFactory: SubtitleParser.Factory): ExtractorsFactory {
        delegate.setSubtitleParserFactory(subtitleParserFactory)
        return this
    }

    @Deprecated("Deprecated in Media3")
    override fun experimentalSetTextTrackTranscodingEnabled(textTrackTranscodingEnabled: Boolean): ExtractorsFactory {
        @Suppress("DEPRECATION")
        delegate.experimentalSetTextTrackTranscodingEnabled(textTrackTranscodingEnabled)
        return this
    }

    override fun experimentalSetCodecsToParseWithinGopSampleDependencies(codecs: Int): ExtractorsFactory {
        delegate.experimentalSetCodecsToParseWithinGopSampleDependencies(codecs)
        return this
    }

    private fun wrap(extractors: Array<Extractor>): Array<Extractor> =
        Array<Extractor>(extractors.size) { index ->
            val extractor = extractors[index]
            val underlying: Any = extractor.underlyingImplementation
            if (underlying is androidx.media3.extractor.mkv.MatroskaExtractor ||
                underlying is com.nuvio.tv.core.player.dvmkv.MatroskaExtractor) CuelessMkvExtractor(extractor) else extractor
        }
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
private class CuelessMkvExtractor(private val delegate: Extractor) : RewrappableExtractor {
    private var inputLength = C.LENGTH_UNSET.toLong()
    private var approximate = false
    private var findCluster = false
    private var seekTimeUs = 0L

    override val wrappedExtractor: Extractor get() = delegate
    override fun rewrap(inner: Extractor): Extractor = CuelessMkvExtractor(inner)
    override fun sniff(input: ExtractorInput) = delegate.sniff(input)
    override fun getSniffFailureDetails(): List<SniffFailure> = delegate.sniffFailureDetails
    override fun getUnderlyingImplementation(): Extractor = delegate.underlyingImplementation
    override fun release() = delegate.release()

    override fun init(output: ExtractorOutput) {
        delegate.init(object : ExtractorOutput by output {
            override fun seekMap(seekMap: SeekMap) {
                val durationUs = seekMap.durationUs
                approximate = seekMap is SeekMap.Unseekable &&
                    durationUs != C.TIME_UNSET && durationUs > 0 &&
                    inputLength != C.LENGTH_UNSET.toLong()
                output.seekMap(if (approximate) ProportionalSeekMap(durationUs, inputLength) else seekMap)
            }
        })
    }

    override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int {
        if (inputLength == C.LENGTH_UNSET.toLong()) inputLength = input.length
        if (findCluster) {
            findCluster = false
            return scanForCluster(input, seekPosition)
        }
        return delegate.read(input, seekPosition)
    }

    override fun seek(position: Long, timeUs: Long) {
        findCluster = approximate && position > 0
        seekTimeUs = timeUs
        delegate.seek(position, timeUs)
    }

    private fun scanForCluster(input: ExtractorInput, seekPosition: PositionHolder): Int {
        val buffer = ByteArray(SCAN_BUFFER_SIZE)
        var window = 0
        var scanned = 0
        while (scanned < MAX_SCAN_BYTES) {
            val read = input.read(buffer, 0, buffer.size)
            if (read == C.RESULT_END_OF_INPUT) break
            val chunkStart = input.position - read
            for (i in 0 until read) {
                window = (window shl 8) or (buffer[i].toInt() and 0xFF)
                if (window == CLUSTER_ID) {
                    val clusterPosition = chunkStart + i - 3
                    delegate.seek(clusterPosition, seekTimeUs)
                    seekPosition.position = clusterPosition
                    return Extractor.RESULT_SEEK
                }
            }
            scanned += read
        }
        Log.w("CuelessMkv", "no Cluster within $scanned bytes, returning to the start")
        delegate.seek(0L, 0L)
        seekPosition.position = 0L
        return Extractor.RESULT_SEEK
    }

    private companion object {
        const val CLUSTER_ID = 0x1F43B675
        const val SCAN_BUFFER_SIZE = 8192
        const val MAX_SCAN_BYTES = 8 * 1024 * 1024
    }
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
private class ProportionalSeekMap(private val durationUs: Long, private val length: Long) : SeekMap {
    override fun isSeekable() = true
    override fun getDurationUs() = durationUs
    override fun getSeekPoints(timeUs: Long): SeekMap.SeekPoints {
        val clamped = timeUs.coerceIn(0L, durationUs)
        val position = (clamped.toDouble() / durationUs * length).toLong().coerceIn(0L, length)
        return SeekMap.SeekPoints(SeekPoint(clamped, position))
    }
}
