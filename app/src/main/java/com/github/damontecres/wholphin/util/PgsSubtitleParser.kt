@file:OptIn(markerClass = [UnstableApi::class])

package com.github.damontecres.wholphin.util

import android.graphics.Bitmap
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.text.Cue
import androidx.media3.common.util.Consumer
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.extractor.text.CuesWithTiming
import androidx.media3.extractor.text.SubtitleParser
import timber.log.Timber
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.Inflater

private const val TAG = "WholphinPGS"

// Code is adapted from https://github.com/androidx/media/blob/release/libraries/extractor/src/main/java/androidx/media3/extractor/text/pgs/PgsParser.java
// Modified to parse external .sup files with timing data

@UnstableApi
class PgsSubtitleParser : SubtitleParser {
    companion object {
        private val cachedResults = ConcurrentHashMap<String, List<CuesWithTiming>>()

        fun cacheResults(
            key: String,
            cues: List<CuesWithTiming>,
        ) {
            cachedResults[key] = cues
            Timber.i("$TAG: Cached ${cues.size} pre-parsed PGS cues for key=$key")
        }

        fun consumeCachedResults(key: String): List<CuesWithTiming>? {
            val result = cachedResults.remove(key)
            if (result != null) {
                Timber.i("$TAG: Consumed ${result.size} cached PGS cues for key=$key")
            }
            return result
        }

        fun clearCache(key: String) {
            cachedResults.remove(key)
        }
    }

    private val bitmapData = ParsableByteArray()
    private val inflatedBuffer = ParsableByteArray()
    private var inflater: Inflater? = null
    private val colors = IntArray(256)

    private var colorsSet = false
    private var planeWidth = 0
    private var planeHeight = 0
    private var bitmapX = 0
    private var bitmapY = 0
    private var bitmapWidth = 0
    private var bitmapHeight = 0
    private var bitmapDataLimit = 0

    private var currentCacheKey: String? = null

    fun setCacheKey(key: String) {
        currentCacheKey = key
    }

    private data class BufferedCue(
        val cue: Cue?,
        val startTimeUs: Long,
    )

    override fun parse(
        data: ByteArray,
        offset: Int,
        length: Int,
        outputOptions: SubtitleParser.OutputOptions,
        output: Consumer<CuesWithTiming>,
    ) {
        // Check for pre-parsed cached results first (used by background pre-parse)
        // The cache key is set via cacheResults() before player.prepare() is called
        if (currentCacheKey != null) {
            val cached = consumeCachedResults(currentCacheKey!!)
            if (cached != null) {
                Timber.i(
                    "$TAG: parse() RETURNING CACHED RESULTS - ${cached.size} cues, key=$currentCacheKey",
                )
                currentCacheKey = null
                for (cuesWithTiming in cached) {
                    output.accept(cuesWithTiming)
                }
                return
            }
            currentCacheKey = null
        }

        val startTimeMs = System.currentTimeMillis()
        Timber.i("$TAG: parse() START - data.size=${data.size}, offset=$offset, length=$length")

        val buffer = ParsableByteArray(data, offset + length)
        buffer.setPosition(offset)

        if (inflater == null) {
            inflater = Inflater()
        }
        if (Util.maybeInflate(buffer, inflatedBuffer, inflater!!)) {
            buffer.reset(inflatedBuffer.getData(), inflatedBuffer.limit())
        }

        var skipCurrentSet = false
        val bufferedCues = mutableListOf<BufferedCue>()

        while (buffer.bytesLeft() >= 13) {
            val sectionStart = buffer.getPosition()
            if (buffer.readUnsignedByte() != 0x50 || buffer.readUnsignedByte() != 0x47) {
                Timber.w("$TAG: Invalid PG magic at position $sectionStart")
                continue
            }

            val pts = buffer.readUnsignedInt()
            val ptsUs = pts * 1_000_000L / 90_000L
            buffer.skipBytes(4)
            val segmentType = buffer.readUnsignedByte()
            val segmentLen = buffer.readUnsignedShort()
            val segmentEnd = buffer.getPosition() + segmentLen

            when (segmentType) {
                0x14 -> {
                    if (!skipCurrentSet) {
                        parsePaletteSection(buffer, segmentLen)
                    }
                }

                0x15 -> {
                    if (!skipCurrentSet) {
                        parseBitmapSection(buffer, segmentLen)
                    }
                }

                0x16 -> {
                    val safeMarginUs = 30_000_000L
                    val isFarBeforeSeek =
                        outputOptions.startTimeUs > 0 &&
                            (ptsUs + safeMarginUs) < outputOptions.startTimeUs
                    if (isFarBeforeSeek) {
                        skipCurrentSet = true
                    }
                    if (!skipCurrentSet) {
                        parseIdentifierSection(buffer, segmentLen)
                    }
                }

                0x17 -> {
                    // WDS - no data needed
                }

                0x80 -> {
                    if (skipCurrentSet) {
                        reset()
                        skipCurrentSet = false
                    } else {
                        val cue = build()
                        if (cue != null) {
                            bufferedCues.add(BufferedCue(cue, ptsUs))
                        } else if (planeWidth > 0 && planeHeight > 0) {
                            bufferedCues.add(BufferedCue(null, ptsUs))
                        }
                        reset()
                    }
                }

                else -> {
                    Timber.w("$TAG: Unknown PGS segment type 0x%02x", segmentType)
                }
            }

            buffer.setPosition(segmentEnd)
        }

        if (bufferedCues.isNotEmpty()) {
            val sorted = bufferedCues.sortedBy { it.startTimeUs }
            for (i in sorted.indices) {
                val current = sorted[i]
                val durationUs =
                    if (i + 1 < sorted.size) {
                        sorted[i + 1].startTimeUs - current.startTimeUs
                    } else {
                        C.TIME_UNSET
                    }
                val cues = if (current.cue != null) listOf(current.cue) else emptyList()
                output.accept(CuesWithTiming(cues, current.startTimeUs, durationUs))
            }
        }

        val elapsedMs = System.currentTimeMillis() - startTimeMs
        Timber.i(
            "$TAG: parse() END - ${bufferedCues.size} cues generated, elapsed=${elapsedMs}ms",
        )
    }

    override fun getCueReplacementBehavior(): Int = Format.CUE_REPLACEMENT_BEHAVIOR_REPLACE

    override fun reset() {
        colorsSet = false
        planeWidth = 0
        planeHeight = 0
        bitmapX = 0
        bitmapY = 0
        bitmapWidth = 0
        bitmapHeight = 0
        bitmapData.reset(0)
        bitmapDataLimit = 0
    }

    private fun parsePaletteSection(
        buffer: ParsableByteArray,
        sectionLength: Int,
    ) {
        if ((sectionLength % 5) != 2) {
            Timber.w("$TAG: PDS: invalid length $sectionLength (must be 5*entries+2)")
            return
        }
        buffer.skipBytes(2)

        colors.fill(0)
        val entryCount = sectionLength / 5
        for (i in 0 until entryCount) {
            val index = buffer.readUnsignedByte()
            val y = buffer.readUnsignedByte()
            val cr = buffer.readUnsignedByte()
            val cb = buffer.readUnsignedByte()
            val a = buffer.readUnsignedByte()

            val r = (y + (1.40200 * (cr - 128)).toInt()).coerceIn(0, 255)
            val g = (y - (0.34414 * (cb - 128)).toInt() - (0.71414 * (cr - 128)).toInt()).coerceIn(0, 255)
            val b = (y + (1.77200 * (cb - 128)).toInt()).coerceIn(0, 255)

            colors[index] = (a shl 24) or (r shl 16) or (g shl 8) or b
        }
        colorsSet = true
    }

    private fun parseBitmapSection(
        buffer: ParsableByteArray,
        sectionLength: Int,
    ) {
        if (sectionLength < 4) {
            Timber.w("$TAG: ODS: length $sectionLength < 4, skipping")
            return
        }

        buffer.skipBytes(3)
        val isBaseSection = (0x80 and buffer.readUnsignedByte()) != 0
        var remainingLength = sectionLength - 4

        if (isBaseSection) {
            if (remainingLength < 7) {
                Timber.w("$TAG: ODS: base section but remaining $remainingLength < 7")
                return
            }
            val totalLength = buffer.readUnsignedInt24()
            if (totalLength < 4) {
                Timber.w("$TAG: ODS: totalLength $totalLength < 4")
                return
            }

            bitmapWidth = buffer.readUnsignedShort()
            bitmapHeight = buffer.readUnsignedShort()
            bitmapData.reset(totalLength - 4)
            bitmapDataLimit = totalLength - 4
            remainingLength -= 7
        } else {
            if (bitmapDataLimit == 0) {
                Timber.w("$TAG: ODS: continuation section but no previous base section")
                return
            }
        }

        val position = bitmapData.getPosition()
        val limit = bitmapData.limit()
        if (position < limit && remainingLength > 0) {
            val bytesToRead = minOf(remainingLength, limit - position)
            buffer.readBytes(bitmapData.getData(), position, bytesToRead)
            bitmapData.setPosition(position + bytesToRead)
        }
    }

    private fun parseIdentifierSection(
        buffer: ParsableByteArray,
        sectionLength: Int,
    ) {
        if (sectionLength < 4) {
            Timber.w("$TAG: PCS: length $sectionLength < 4")
            return
        }

        planeWidth = buffer.readUnsignedShort()
        planeHeight = buffer.readUnsignedShort()

        if (sectionLength < 19) {
            buffer.skipBytes(sectionLength - 4)
            return
        }

        buffer.skipBytes(11)
        bitmapX = buffer.readUnsignedShort()
        bitmapY = buffer.readUnsignedShort()
    }

    private fun build(): Cue? {
        if (planeWidth == 0 || planeHeight == 0 ||
            bitmapWidth == 0 || bitmapHeight == 0 ||
            bitmapData.limit() == 0 ||
            bitmapData.getPosition() != bitmapData.limit() ||
            !colorsSet
        ) {
            return null
        }

        bitmapData.setPosition(0)
        val argbBitmapData = IntArray(bitmapWidth * bitmapHeight)
        var argbIndex = 0

        while (argbIndex < argbBitmapData.size) {
            val colorIndex = bitmapData.readUnsignedByte()
            if (colorIndex != 0) {
                argbBitmapData[argbIndex++] = colors[colorIndex]
            } else {
                val switchBits = bitmapData.readUnsignedByte()
                if (switchBits != 0) {
                    val runLength =
                        if ((switchBits and 0x40) == 0) {
                            (switchBits and 0x3F)
                        } else {
                            ((switchBits and 0x3F) shl 8) or bitmapData.readUnsignedByte()
                        }
                    val color =
                        if ((switchBits and 0x80) == 0) {
                            colors[0]
                        } else {
                            colors[bitmapData.readUnsignedByte()]
                        }
                    for (j in 0 until runLength) {
                        if (argbIndex < argbBitmapData.size) {
                            argbBitmapData[argbIndex++] = color
                        }
                    }
                }
            }
        }

        val bitmap = Bitmap.createBitmap(argbBitmapData, bitmapWidth, bitmapHeight, Bitmap.Config.ARGB_8888)

        return Cue
            .Builder()
            .setBitmap(bitmap)
            .setPosition(bitmapX.toFloat() / planeWidth)
            .setPositionAnchor(Cue.ANCHOR_TYPE_START)
            .setLine(bitmapY.toFloat() / planeHeight, Cue.LINE_TYPE_FRACTION)
            .setLineAnchor(Cue.ANCHOR_TYPE_START)
            .setSize(bitmapWidth.toFloat() / planeWidth)
            .setBitmapHeight(bitmapHeight.toFloat() / planeHeight)
            .build()
    }
}
