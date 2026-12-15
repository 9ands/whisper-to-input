package com.example.whispertoinput

import com.example.whispertoinput.recorder.RecordingStopPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer

class RecordingStopPolicyTest {
    @get:Rule
    val temporary = TemporaryFolder()

    @Test
    fun configuredRecordingSizeLeavesHeadroomBelowUploadLimit() {
        assertEquals(120_000, RecordingStopPolicy.MAX_DURATION_MS)
        assertEquals(20L * 1024L * 1024L, RecordingStopPolicy.MAX_FILE_SIZE_BYTES)
        assertEquals(TranscriptionProtocol.MAX_AUDIO_BYTES, RecordingStopPolicy.MAX_ACCEPTED_FILE_SIZE_BYTES)
        assertTrue(RecordingStopPolicy.MAX_FILE_SIZE_BYTES < RecordingStopPolicy.MAX_ACCEPTED_FILE_SIZE_BYTES)
    }

    @Test
    fun normalStopKeepsValidFilesUpToUploadLimitIncludingMuxerOverrunAboveRecorderCap() {
        val normalFile = writeFinalizedMp4(temporary.newFile("normal.m4a"))
        val keptNormal = RecordingStopPolicy.finishStop(
            file = normalFile,
            keepOutput = true,
            nativeErrorOccurred = false,
            detachListeners = {},
            stopRecorder = {},
            releaseRecorder = {},
        )
        assertSame(normalFile, keptNormal)
        assertTrue(normalFile.exists())

        val exactRecorderCap = writeSparseFinalizedMp4(
            temporary.newFile("exact-20mib.m4a"),
            totalLength = RecordingStopPolicy.MAX_FILE_SIZE_BYTES,
        )
        assertSame(
            exactRecorderCap,
            RecordingStopPolicy.finishStop(
                file = exactRecorderCap,
                keepOutput = true,
                nativeErrorOccurred = false,
                detachListeners = {},
                stopRecorder = {},
                releaseRecorder = {},
            ),
        )
        assertTrue(exactRecorderCap.exists())

        val moovOverrunFile = writeSparseFinalizedMp4(
            temporary.newFile("over-20mib-with-moov.m4a"),
            totalLength = RecordingStopPolicy.MAX_FILE_SIZE_BYTES + 128L * 1024L,
        )
        assertSame(
            moovOverrunFile,
            RecordingStopPolicy.finishStop(
                file = moovOverrunFile,
                keepOutput = true,
                nativeErrorOccurred = false,
                detachListeners = {},
                stopRecorder = {},
                releaseRecorder = {},
            ),
        )
        assertTrue(moovOverrunFile.exists())

        val exactUploadLimit = writeSparseFinalizedMp4(
            temporary.newFile("exact-25mib.m4a"),
            totalLength = RecordingStopPolicy.MAX_ACCEPTED_FILE_SIZE_BYTES,
        )
        assertSame(
            exactUploadLimit,
            RecordingStopPolicy.finishStop(
                file = exactUploadLimit,
                keepOutput = true,
                nativeErrorOccurred = false,
                detachListeners = {},
                stopRecorder = {},
                releaseRecorder = {},
            ),
        )
        assertTrue(exactUploadLimit.exists())
    }

    @Test
    fun normalStopDeletesEmptyAndOversizedFilesAndRejectsMissingOrDirectoryPaths() {
        val emptyFile = temporary.newFile("empty.m4a")
        assertNull(
            RecordingStopPolicy.finishStop(
                file = emptyFile,
                keepOutput = true,
                nativeErrorOccurred = false,
                detachListeners = {},
                stopRecorder = {},
                releaseRecorder = {},
            ),
        )
        assertFalse(emptyFile.exists())

        val oversized = writeSparseFinalizedMp4(
            temporary.newFile("over-25mib.m4a"),
            totalLength = RecordingStopPolicy.MAX_ACCEPTED_FILE_SIZE_BYTES + 1L,
        )
        assertNull(
            RecordingStopPolicy.finishStop(
                file = oversized,
                keepOutput = true,
                nativeErrorOccurred = false,
                detachListeners = {},
                stopRecorder = {},
                releaseRecorder = {},
            ),
        )
        assertFalse(oversized.exists())

        val missing = File(temporary.root, "missing.m4a")
        assertNull(
            RecordingStopPolicy.finishStop(
                file = missing,
                keepOutput = true,
                nativeErrorOccurred = false,
                detachListeners = {},
                stopRecorder = {},
                releaseRecorder = {},
            ),
        )

        val dir = temporary.newFolder("not-a-file")
        assertFalse(
            RecordingStopPolicy.shouldKeepOutput(
                file = dir,
                stopSucceeded = true,
                nativeErrorOccurred = false,
            ),
        )
    }

    @Test
    fun stopRuntimeExceptionKeepsFinalizedMp4FromAutoStoppedRecorderEvenAbove20MiB() {
        val standardAutoStopped = writeFinalizedMp4(temporary.newFile("max-duration.m4a"))
        val keptDuration = RecordingStopPolicy.finishStop(
            file = standardAutoStopped,
            keepOutput = true,
            nativeErrorOccurred = false,
            detachListeners = {},
            stopRecorder = { throw RuntimeException("stop failed: -1007") },
            releaseRecorder = {},
        )
        assertSame(standardAutoStopped, keptDuration)
        assertTrue(standardAutoStopped.exists())

        val maxFilesizeWithMoovOverrun = writeSparseFinalizedMp4(
            temporary.newFile("max-filesize.m4a"),
            totalLength = RecordingStopPolicy.MAX_FILE_SIZE_BYTES + 256L * 1024L,
        )
        val keptFilesize = RecordingStopPolicy.finishStop(
            file = maxFilesizeWithMoovOverrun,
            keepOutput = true,
            nativeErrorOccurred = false,
            detachListeners = {},
            stopRecorder = { throw IllegalStateException("already auto-stopped") },
            releaseRecorder = {},
        )
        assertSame(maxFilesizeWithMoovOverrun, keptFilesize)
        assertTrue(maxFilesizeWithMoovOverrun.exists())

        val exactUploadCeiling = writeSparseFinalizedMp4(
            temporary.newFile("max-upload-exact.m4a"),
            totalLength = RecordingStopPolicy.MAX_ACCEPTED_FILE_SIZE_BYTES,
        )
        assertSame(
            exactUploadCeiling,
            RecordingStopPolicy.finishStop(
                file = exactUploadCeiling,
                keepOutput = true,
                nativeErrorOccurred = false,
                detachListeners = {},
                stopRecorder = { throw RuntimeException("stop failed") },
                releaseRecorder = {},
            ),
        )
        assertTrue(exactUploadCeiling.exists())

        val overUploadCeiling = writeSparseFinalizedMp4(
            temporary.newFile("over-upload-ceiling.m4a"),
            totalLength = RecordingStopPolicy.MAX_ACCEPTED_FILE_SIZE_BYTES + 1L,
        )
        assertNull(
            RecordingStopPolicy.finishStop(
                file = overUploadCeiling,
                keepOutput = true,
                nativeErrorOccurred = false,
                detachListeners = {},
                stopRecorder = { throw RuntimeException("stop failed") },
                releaseRecorder = {},
            ),
        )
        assertFalse(overUploadCeiling.exists())
    }

    @Test
    fun stopRuntimeExceptionAcceptsValidMp4ContainerVariations() {
        // Fast-start: ftyp -> free (empty 8-byte box) -> moov (with udta + mvhd + trak) -> mdat (to EOF).
        val fastStart = temporary.newFile("fast-start.m4a").apply {
            writeBytes(
                concat(
                    ftypBox(),
                    box("free", ByteArray(0)),
                    box("moov", concat(box("udta", byteArrayOf(1, 2)), mvhdBox(), trakBox())),
                    toEofBox("mdat", byteArrayOf(0x21, 0x10, 0x05, 0x20)),
                ),
            )
        }
        assertTrue(RecordingStopPolicy.isFinalizedMp4(fastStart))

        // 64-bit extended mdat (size == 1) + trailing moov with size == 0 (to EOF).
        val extendedMdat = temporary.newFile("extended-mdat.m4a").apply {
            writeBytes(
                concat(
                    ftypBox(),
                    extendedBox("mdat", byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)),
                    toEofBox("moov", concat(mvhdBox(), trakBox())),
                ),
            )
        }
        assertTrue(RecordingStopPolicy.isFinalizedMp4(extendedMdat))

        // Empty placeholder mdat followed by a real mdat and 64-bit extended moov.
        val multiMdat = temporary.newFile("multi-mdat.m4a").apply {
            writeBytes(
                concat(
                    ftypBox(),
                    box("mdat", ByteArray(0)),
                    box("mdat", byteArrayOf(9, 8, 7)),
                    extendedBox("moov", concat(mvhdBox(), trakBox())),
                ),
            )
        }
        assertTrue(RecordingStopPolicy.isFinalizedMp4(multiMdat))
    }

    @Test
    fun stopRuntimeExceptionDeletesTooShortUnfinalizedAndCorruptCaptures() {
        val invalidPayloads = linkedMapOf(
            "empty" to ByteArray(0),
            "only-ftyp" to ftypBox(),
            "unfinalized-streaming-mdat" to concat(ftypBox(), toEofBox("mdat", byteArrayOf(1, 2, 3, 4))),
            "unfinalized-fixed-mdat-no-moov" to concat(ftypBox(), box("mdat", byteArrayOf(1, 2, 3, 4))),
            "empty-mdat-with-moov" to concat(ftypBox(), box("mdat", ByteArray(0)), moovBox()),
            "moov-without-trak" to concat(ftypBox(), box("mdat", byteArrayOf(1, 2)), box("moov", mvhdBox())),
            "moov-without-mvhd" to concat(ftypBox(), box("mdat", byteArrayOf(1, 2)), box("moov", trakBox())),
            "empty-mvhd-payload" to concat(
                ftypBox(),
                box("mdat", byteArrayOf(1, 2)),
                box("moov", concat(box("mvhd", ByteArray(0)), trakBox())),
            ),
            "empty-trak-payload" to concat(
                ftypBox(),
                box("mdat", byteArrayOf(1, 2)),
                box("moov", concat(mvhdBox(), box("trak", ByteArray(0)))),
            ),
            "missing-ftyp" to concat(box("mdat", byteArrayOf(1, 2, 3)), moovBox()),
            "short-ftyp-payload" to concat(box("ftyp", byteArrayOf(1, 2, 3, 4)), box("mdat", byteArrayOf(1)), moovBox()),
            "truncated-moov" to run {
                val full = concat(ftypBox(), box("mdat", byteArrayOf(1, 2, 3)), moovBox())
                full.copyOf(full.size - 1)
            },
            "trailing-garbage-bytes" to concat(
                ftypBox(),
                box("mdat", byteArrayOf(1, 2, 3)),
                moovBox(),
                byteArrayOf(0x01, 0x02, 0x03),
            ),
            "invalid-box-size-between-2-and-7" to concat(
                ftypBox(),
                ByteBuffer.allocate(8).putInt(4).put("mdat".toByteArray(Charsets.US_ASCII)).array(),
            ),
            "extended-size-below-16" to concat(
                ftypBox(),
                ByteBuffer.allocate(16)
                    .putInt(1)
                    .put("mdat".toByteArray(Charsets.US_ASCII))
                    .putLong(12L)
                    .array(),
                moovBox(),
            ),
            "extended-size-exceeds-eof" to concat(
                ftypBox(),
                ByteBuffer.allocate(16)
                    .putInt(1)
                    .put("mdat".toByteArray(Charsets.US_ASCII))
                    .putLong(10_000L)
                    .array(),
            ),
            "extended-size-negative-64bit" to concat(
                ftypBox(),
                ByteBuffer.allocate(16)
                    .putInt(1)
                    .put("mdat".toByteArray(Charsets.US_ASCII))
                    .putLong(-1L)
                    .array(),
            ),
            "moov-child-overflows-moov" to concat(
                ftypBox(),
                box("mdat", byteArrayOf(1, 2, 3)),
                box(
                    "moov",
                    concat(
                        mvhdBox(),
                        ByteBuffer.allocate(12)
                            .putInt(64)
                            .put("trak".toByteArray(Charsets.US_ASCII))
                            .putInt(1)
                            .array(),
                    ),
                ),
            ),
            "random-non-mp4-bytes" to byteArrayOf(0x12, 0x34, 0x56, 0x78, 0x00, 0x11, 0x22, 0x33, 0x44),
            "zero-filled" to ByteArray(64),
            "too-many-top-level-boxes" to run {
                val out = ByteArrayOutputStream()
                out.write(ftypBox())
                repeat(1025) { out.write(box("free", ByteArray(0))) }
                out.write(box("mdat", byteArrayOf(1, 2)))
                out.write(moovBox())
                out.toByteArray()
            },
        )

        for ((name, bytes) in invalidPayloads) {
            val file = temporary.newFile("$name.m4a").apply { writeBytes(bytes) }
            val result = RecordingStopPolicy.finishStop(
                file = file,
                keepOutput = true,
                nativeErrorOccurred = false,
                detachListeners = {},
                stopRecorder = { throw RuntimeException("stop failed") },
                releaseRecorder = {},
            )
            assertNull("Expected invalid capture '$name' to be rejected", result)
            assertFalse("Expected invalid capture '$name' to be deleted", file.exists())
        }
    }

    @Test
    fun nativeErrorAndCancelAlwaysDeleteEvenValidFinalizedRecordings() {
        val erroredAfterSuccessfulStop = writeFinalizedMp4(temporary.newFile("errored-ok-stop.m4a"))
        assertNull(
            RecordingStopPolicy.finishStop(
                file = erroredAfterSuccessfulStop,
                keepOutput = true,
                nativeErrorOccurred = true,
                detachListeners = {},
                stopRecorder = {},
                releaseRecorder = {},
            ),
        )
        assertFalse(erroredAfterSuccessfulStop.exists())

        val erroredAfterThrownStop = writeFinalizedMp4(temporary.newFile("errored-thrown-stop.m4a"))
        assertNull(
            RecordingStopPolicy.finishStop(
                file = erroredAfterThrownStop,
                keepOutput = true,
                nativeErrorOccurred = true,
                detachListeners = {},
                stopRecorder = { throw RuntimeException("stop failed") },
                releaseRecorder = {},
            ),
        )
        assertFalse(erroredAfterThrownStop.exists())

        val cancelledValid = writeFinalizedMp4(temporary.newFile("cancelled.m4a"))
        assertNull(
            RecordingStopPolicy.finishStop(
                file = cancelledValid,
                keepOutput = false,
                nativeErrorOccurred = false,
                detachListeners = {},
                stopRecorder = {},
                releaseRecorder = {},
            ),
        )
        assertFalse(cancelledValid.exists())
    }

    @Test
    fun finishStopDetachesBeforeStopAndAlwaysReleasesBeforeInspectingOutput() {
        val file = temporary.newFile("flushed-on-release.m4a")
        val events = mutableListOf<String>()

        val result = RecordingStopPolicy.finishStop(
            file = file,
            keepOutput = true,
            nativeErrorOccurred = false,
            detachListeners = { events += "detach" },
            stopRecorder = {
                events += "stop"
                throw RuntimeException("already stopped")
            },
            releaseRecorder = {
                events += "release"
                // Simulate native release flushing/closing the finalized MP4 descriptor before validation.
                writeFinalizedMp4(file)
            },
        )

        assertEquals(listOf("detach", "stop", "release"), events)
        assertSame(file, result)
        assertTrue(file.exists())

        val releaseEvents = mutableListOf<String>()
        val brokenFile = temporary.newFile("detach-throws.m4a")
        assertNull(
            RecordingStopPolicy.finishStop(
                file = brokenFile,
                keepOutput = true,
                nativeErrorOccurred = false,
                detachListeners = {
                    releaseEvents += "detach"
                    throw IllegalStateException("listener detach failed")
                },
                stopRecorder = {
                    releaseEvents += "stop"
                    throw RuntimeException("stop failed")
                },
                releaseRecorder = { releaseEvents += "release" },
            ),
        )
        assertEquals(listOf("detach", "stop", "release"), releaseEvents)
        assertFalse(brokenFile.exists())
    }

    private fun writeFinalizedMp4(file: File): File {
        file.writeBytes(concat(ftypBox(), box("mdat", byteArrayOf(0x11, 0x22, 0x33, 0x44)), moovBox()))
        return file
    }

    private fun writeSparseFinalizedMp4(file: File, totalLength: Long): File {
        val ftyp = ftypBox()
        val moov = moovBox()
        val mdatSize = totalLength - ftyp.size - moov.size
        require(mdatSize > 8L) { "totalLength too small for sparse MP4" }
        val mdatHeader = ByteBuffer.allocate(8)
            .putInt(mdatSize.toInt())
            .put("mdat".toByteArray(Charsets.US_ASCII))
            .array()
        RandomAccessFile(file, "rw").use { raf ->
            raf.setLength(0L)
            raf.write(ftyp)
            raf.write(mdatHeader)
            raf.seek(ftyp.size.toLong() + mdatSize)
            raf.write(moov)
        }
        assertEquals(totalLength, file.length())
        return file
    }

    private fun ftypBox(): ByteArray = box(
        "ftyp",
        "mp42\u0000\u0000\u0000\u0000isommp42".toByteArray(Charsets.ISO_8859_1),
    )

    private fun mvhdBox(): ByteArray = box("mvhd", ByteArray(16) { 1 })

    private fun trakBox(): ByteArray = box("trak", ByteArray(16) { 2 })

    private fun moovBox(): ByteArray = box("moov", concat(mvhdBox(), trakBox()))

    private fun box(type: String, payload: ByteArray): ByteArray {
        require(type.length == 4)
        return ByteBuffer.allocate(8 + payload.size)
            .putInt(8 + payload.size)
            .put(type.toByteArray(Charsets.US_ASCII))
            .put(payload)
            .array()
    }

    private fun extendedBox(type: String, payload: ByteArray): ByteArray {
        require(type.length == 4)
        return ByteBuffer.allocate(16 + payload.size)
            .putInt(1)
            .put(type.toByteArray(Charsets.US_ASCII))
            .putLong(16L + payload.size)
            .put(payload)
            .array()
    }

    private fun toEofBox(type: String, payload: ByteArray): ByteArray {
        require(type.length == 4)
        return ByteBuffer.allocate(8 + payload.size)
            .putInt(0)
            .put(type.toByteArray(Charsets.US_ASCII))
            .put(payload)
            .array()
    }

    private fun concat(vararg chunks: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        chunks.forEach { out.write(it) }
        return out.toByteArray()
    }
}
