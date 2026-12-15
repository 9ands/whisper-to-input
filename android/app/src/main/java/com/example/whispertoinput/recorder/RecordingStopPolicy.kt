package com.example.whispertoinput.recorder

import com.example.whispertoinput.TranscriptionProtocol
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

/**
 * Pure-JVM stop and output-file validation policy for [RecorderManager].
 *
 * `MediaRecorder.setMaxFileSize` is capped below [TranscriptionProtocol.MAX_AUDIO_BYTES] so
 * finalizing the MP4 `moov` box / muxer metadata has headroom under the upload ceiling. When a
 * recording reaches max duration/filesize or is auto-stopped by the native HAL, calling
 * `MediaRecorder.stop()` can throw [RuntimeException] even though the MP4 on disk was already
 * finalized; keeping only structurally finalized MP4 files preserves those captures while still
 * discarding genuine too-short or interrupted stops.
 */
internal object RecordingStopPolicy {
    const val MAX_DURATION_MS = 120_000
    const val MAX_FILE_SIZE_BYTES = 20L * 1024L * 1024L
    const val MAX_ACCEPTED_FILE_SIZE_BYTES = TranscriptionProtocol.MAX_AUDIO_BYTES

    private const val MIN_BOX_HEADER_BYTES = 8L
    private const val EXTENDED_BOX_HEADER_BYTES = 16L
    private const val MIN_FTYP_PAYLOAD_BYTES = 8L
    private const val MAX_SCANNED_BOXES = 1024

    private val BOX_FTYP = fourCc('f', 't', 'y', 'p')
    private val BOX_MOOV = fourCc('m', 'o', 'o', 'v')
    private val BOX_MDAT = fourCc('m', 'd', 'a', 't')
    private val BOX_MVHD = fourCc('m', 'v', 'h', 'd')
    private val BOX_TRAK = fourCc('t', 'r', 'a', 'k')

    fun finishStop(
        file: File?,
        keepOutput: Boolean,
        nativeErrorOccurred: Boolean,
        detachListeners: () -> Unit,
        stopRecorder: () -> Unit,
        releaseRecorder: () -> Unit,
        maxAcceptedFileSizeBytes: Long = MAX_ACCEPTED_FILE_SIZE_BYTES,
    ): File? {
        val stopSucceeded = try {
            runCatching { detachListeners() }
            stopRecorder()
            true
        } catch (_: RuntimeException) {
            false
        } finally {
            releaseRecorder()
        }
        if (!keepOutput) {
            file?.delete()
            return null
        }
        if (!shouldKeepOutput(
                file = file,
                stopSucceeded = stopSucceeded,
                nativeErrorOccurred = nativeErrorOccurred,
                maxAcceptedFileSizeBytes = maxAcceptedFileSizeBytes,
            )
        ) {
            file?.delete()
            return null
        }
        return file
    }

    fun shouldKeepOutput(
        file: File?,
        stopSucceeded: Boolean,
        nativeErrorOccurred: Boolean,
        maxAcceptedFileSizeBytes: Long = MAX_ACCEPTED_FILE_SIZE_BYTES,
    ): Boolean {
        if (nativeErrorOccurred || file == null || !file.isFile) return false
        val length = file.length()
        if (length !in 1L..maxAcceptedFileSizeBytes) return false
        if (stopSucceeded) return true
        return isFinalizedMp4(file, length)
    }

    fun isFinalizedMp4(file: File, expectedLength: Long = file.length()): Boolean {
        if (!file.isFile || expectedLength < MIN_BOX_HEADER_BYTES) return false
        return try {
            RandomAccessFile(file, "r").use { raf ->
                val actualLength = raf.length()
                if (actualLength != expectedLength || actualLength < MIN_BOX_HEADER_BYTES) {
                    return false
                }
                scanTopLevelBoxes(raf, actualLength)
            }
        } catch (_: IOException) {
            false
        } catch (_: SecurityException) {
            false
        }
    }

    private fun scanTopLevelBoxes(raf: RandomAccessFile, fileLength: Long): Boolean {
        var hasFtyp = false
        var hasValidMoov = false
        var hasNonEmptyMdat = false
        val header = ByteArray(8)
        val extended = ByteArray(8)
        var offset = 0L
        var boxCount = 0

        while (offset < fileLength) {
            if (++boxCount > MAX_SCANNED_BOXES) return false
            val box = readBoxHeader(raf, offset, fileLength, header, extended) ?: return false
            val payloadStart = offset + box.headerSize
            val payloadEnd = offset + box.boxSize
            val payloadSize = box.boxSize - box.headerSize
            when (box.type) {
                BOX_FTYP -> {
                    if (payloadSize < MIN_FTYP_PAYLOAD_BYTES) return false
                    hasFtyp = true
                }
                BOX_MDAT -> {
                    if (payloadSize > 0L) hasNonEmptyMdat = true
                }
                BOX_MOOV -> {
                    if (payloadSize < MIN_BOX_HEADER_BYTES || !hasValidMoovChildren(raf, payloadStart, payloadEnd)) {
                        return false
                    }
                    hasValidMoov = true
                }
            }
            offset = payloadEnd
        }

        return hasFtyp && hasValidMoov && hasNonEmptyMdat
    }

    private fun hasValidMoovChildren(raf: RandomAccessFile, startOffset: Long, endOffset: Long): Boolean {
        var hasMvhd = false
        var hasTrak = false
        val header = ByteArray(8)
        val extended = ByteArray(8)
        var offset = startOffset
        var boxCount = 0

        while (offset < endOffset) {
            if (++boxCount > MAX_SCANNED_BOXES) return false
            val box = readBoxHeader(raf, offset, endOffset, header, extended) ?: return false
            val payloadSize = box.boxSize - box.headerSize
            when (box.type) {
                BOX_MVHD -> {
                    if (payloadSize <= 0L) return false
                    hasMvhd = true
                }
                BOX_TRAK -> {
                    if (payloadSize <= 0L) return false
                    hasTrak = true
                }
            }
            offset += box.boxSize
        }

        return hasMvhd && hasTrak
    }

    private class BoxHeader(
        val type: Int,
        val headerSize: Long,
        val boxSize: Long,
    )

    private fun readBoxHeader(
        raf: RandomAccessFile,
        offset: Long,
        limit: Long,
        header: ByteArray,
        extended: ByteArray,
    ): BoxHeader? {
        val remaining = limit - offset
        if (remaining < MIN_BOX_HEADER_BYTES) return null
        raf.seek(offset)
        raf.readFully(header)
        val rawSize = readUInt32(header, 0)
        val type = readInt32(header, 4)
        if (type == 0) return null
        return when {
            rawSize == 0L -> {
                if (!isPrintableFourCc(type)) return null
                BoxHeader(type = type, headerSize = MIN_BOX_HEADER_BYTES, boxSize = remaining)
            }
            rawSize == 1L -> {
                if (remaining < EXTENDED_BOX_HEADER_BYTES) return null
                raf.readFully(extended)
                val largeSize = readInt64(extended, 0)
                if (largeSize < EXTENDED_BOX_HEADER_BYTES || largeSize > remaining) return null
                BoxHeader(type = type, headerSize = EXTENDED_BOX_HEADER_BYTES, boxSize = largeSize)
            }
            rawSize < MIN_BOX_HEADER_BYTES || rawSize > remaining -> null
            else -> BoxHeader(type = type, headerSize = MIN_BOX_HEADER_BYTES, boxSize = rawSize)
        }
    }

    private fun fourCc(a: Char, b: Char, c: Char, d: Char): Int =
        (a.code shl 24) or (b.code shl 16) or (c.code shl 8) or d.code

    private fun readInt32(buffer: ByteArray, offset: Int): Int =
        ((buffer[offset].toInt() and 0xFF) shl 24) or
            ((buffer[offset + 1].toInt() and 0xFF) shl 16) or
            ((buffer[offset + 2].toInt() and 0xFF) shl 8) or
            (buffer[offset + 3].toInt() and 0xFF)

    private fun readUInt32(buffer: ByteArray, offset: Int): Long =
        readInt32(buffer, offset).toLong() and 0xFFFF_FFFFL

    private fun readInt64(buffer: ByteArray, offset: Int): Long =
        (readUInt32(buffer, offset) shl 32) or readUInt32(buffer, offset + 4)

    private fun isPrintableFourCc(type: Int): Boolean =
        ((type ushr 24) and 0xFF) in 0x20..0x7E &&
            ((type ushr 16) and 0xFF) in 0x20..0x7E &&
            ((type ushr 8) and 0xFF) in 0x20..0x7E &&
            (type and 0xFF) in 0x20..0x7E
}
