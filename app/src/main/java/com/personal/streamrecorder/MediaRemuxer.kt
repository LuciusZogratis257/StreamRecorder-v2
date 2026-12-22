package com.personal.streamrecorder

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.nio.ByteBuffer

object MediaRemuxer {
    /**
     * Remux sin recodificar usando MediaExtractor + MediaMuxer.
     * Corrige timestamps no monotonicos / negativos (problema tipico en lives de X/Twitter).
     */
    fun remuxToMp4(inputFile: File, outputFile: File, onLog: (String) -> Unit): Boolean {
        val extractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        return try {
            if (!inputFile.exists() || inputFile.length() < 1024L) return false
            if (outputFile.exists()) outputFile.delete()

            extractor.setDataSource(inputFile.absolutePath)
            val trackCount = extractor.trackCount
            if (trackCount <= 0) {
                onLog("MediaMuxer: sin pistas detectadas")
                return false
            }

            muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val trackMap = HashMap<Int, Int>()
            var maxBufferSize = 1024 * 1024

            for (i in 0 until trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("video/") || mime.startsWith("audio/")) {
                    extractor.selectTrack(i)
                    val outIdx = muxer.addTrack(format)
                    trackMap[i] = outIdx
                    if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                        val size = format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE)
                        if (size > maxBufferSize) maxBufferSize = size
                    }
                }
            }

            if (trackMap.isEmpty()) {
                onLog("MediaMuxer: sin pistas de audio/video compatibles")
                return false
            }

            muxer.start()
            val buffer = ByteBuffer.allocateDirect(maxBufferSize.coerceAtLeast(2 * 1024 * 1024))
            val info = MediaCodec.BufferInfo()

            var basePtsUs: Long? = null
            val lastPtsUs = HashMap<Int, Long>()
            var framesWritten = 0

            while (true) {
                val inTrack = extractor.sampleTrackIndex
                if (inTrack < 0) break
                val outTrack = trackMap[inTrack]
                if (outTrack == null) {
                    extractor.advance()
                    continue
                }

                buffer.clear()
                val sampleSize = extractor.readSampleData(buffer, 0)
                if (sampleSize < 0) break
                if (sampleSize == 0) {
                    extractor.advance()
                    continue
                }

                val rawPts = extractor.sampleTime
                if (rawPts < 0) {
                    extractor.advance()
                    continue
                }
                if (basePtsUs == null) basePtsUs = rawPts
                var normalizedPts = rawPts - basePtsUs
                if (normalizedPts < 0L) normalizedPts = 0L
                val prev = lastPtsUs[outTrack]
                if (prev != null && normalizedPts <= prev) {
                    normalizedPts = prev + 1L
                }
                lastPtsUs[outTrack] = normalizedPts

                val extFlags = extractor.sampleFlags
                var muxFlags = 0
                if ((extFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                    muxFlags = muxFlags or MediaCodec.BUFFER_FLAG_KEY_FRAME
                }
                if ((extFlags and MediaExtractor.SAMPLE_FLAG_PARTIAL_FRAME) != 0) {
                    muxFlags = muxFlags or MediaCodec.BUFFER_FLAG_PARTIAL_FRAME
                }

                info.offset = 0
                info.size = sampleSize
                info.presentationTimeUs = normalizedPts
                info.flags = muxFlags

                muxer.writeSampleData(outTrack, buffer, info)
                framesWritten++
                extractor.advance()
            }

            muxer.stop()
            val ok = framesWritten > 0 && outputFile.exists() && outputFile.length() > 1024L
            if (ok) {
                onLog("MediaMuxer OK ($framesWritten muestras, ${StorageHelper.formatBytes(outputFile.length())})")
            } else {
                outputFile.delete()
                onLog("MediaMuxer: salida invalida")
            }
            ok
        } catch (e: Exception) {
            onLog("MediaMuxer fallo: ${e.message}")
            try {
                if (outputFile.exists()) outputFile.delete()
            } catch (_: Exception) {
            }
            false
        } finally {
            try {
                extractor.release()
            } catch (_: Exception) {
            }
            try {
                muxer?.release()
            } catch (_: Exception) {
            }
        }
    }
}
