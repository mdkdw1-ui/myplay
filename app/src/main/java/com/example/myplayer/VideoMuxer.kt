package com.example.myplayer

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.util.Log
import java.io.File
import java.nio.ByteBuffer

/**
 * 영상 트랙(mp4)과 음성 트랙(m4a)을 하나의 mp4로 합친다.
 *
 * 서버(/opt/myapi)의 /media_video_only는 video-only DASH 스트림이라 음성이 없고,
 * /media_download는 아예 video-only 포맷을 받아 온다. 그래서 다운로드 파일은
 * 기기에서 두 트랙을 합쳐야 소리가 난다. Google Play 서비스가 없어도 되는
 * 안드로이드 기본 API(MediaExtractor + MediaMuxer)만 쓴다.
 */
object VideoMuxer {

    private const val TAG = "VideoMuxer"
    private const val MIN_BYTES = 80_000L

    data class Probe(
        val hasVideo: Boolean,
        val hasAudio: Boolean,
        val durationMs: Long,
        val height: Int = 0,
        val width: Int = 0
    )

    /** 파일이 실제로 재생 가능한 트랙을 갖는지 확인. 파싱 실패면 null. */
    fun probe(file: File): Probe? {
        if (!file.exists() || file.length() < 1024) return null
        val ex = MediaExtractor()
        return try {
            ex.setDataSource(file.absolutePath)
            var hasVideo = false
            var hasAudio = false
            var durUs = 0L
            var height = 0
            var width = 0
            for (i in 0 until ex.trackCount) {
                val fmt = ex.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("video/")) {
                    hasVideo = true
                    if (fmt.containsKey(MediaFormat.KEY_DURATION)) {
                        durUs = maxOf(durUs, fmt.getLong(MediaFormat.KEY_DURATION))
                    }
                    if (fmt.containsKey(MediaFormat.KEY_HEIGHT)) {
                        height = maxOf(height, fmt.getInteger(MediaFormat.KEY_HEIGHT))
                    }
                    if (fmt.containsKey(MediaFormat.KEY_WIDTH)) {
                        width = maxOf(width, fmt.getInteger(MediaFormat.KEY_WIDTH))
                    }
                } else if (mime.startsWith("audio/")) {
                    hasAudio = true
                }
            }
            Probe(hasVideo, hasAudio, durUs / 1000, height, width)
        } catch (t: Throwable) {
            Log.w(TAG, "probe fail ${file.name}: ${t.message}")
            null
        } finally {
            try { ex.release() } catch (_: Throwable) {}
        }
    }

    /**
     * video + audio → out(mp4).
     * 실패하면 false를 돌려주고 out은 지운다. onProgress는 0..100.
     */
    fun mux(
        video: File,
        audio: File,
        out: File,
        onProgress: (Int) -> Unit = {}
    ): Boolean {
        var vEx: MediaExtractor? = null
        var aEx: MediaExtractor? = null
        var muxer: MediaMuxer? = null
        var ok = false
        try {
            vEx = MediaExtractor().apply { setDataSource(video.absolutePath) }
            val vIdx = firstTrackOf(vEx, "video/")
            if (vIdx < 0) {
                Log.e(TAG, "no video track in ${video.name}")
                return false
            }
            aEx = MediaExtractor().apply { setDataSource(audio.absolutePath) }
            val aIdx = firstTrackOf(aEx, "audio/")
            if (aIdx < 0) {
                Log.e(TAG, "no audio track in ${audio.name}")
                return false
            }

            vEx.selectTrack(vIdx)
            aEx.selectTrack(aIdx)
            val vFmt = vEx.getTrackFormat(vIdx)
            val aFmt = aEx.getTrackFormat(aIdx)
            val vDurUs = if (vFmt.containsKey(MediaFormat.KEY_DURATION))
                vFmt.getLong(MediaFormat.KEY_DURATION) else 0L

            if (out.exists()) out.delete()
            muxer = MediaMuxer(out.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val vOut = muxer.addTrack(vFmt)
            val aOut = muxer.addTrack(aFmt)
            muxer.start()

            // 샘플 한 개가 버퍼보다 크면 readSampleData가 -1을 주고 그 프레임이 빠진다.
            // 트랙 포맷의 MAX_INPUT_SIZE를 우선 사용한다.
            val vMax = if (vFmt.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE))
                vFmt.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE) else 0
            val aMax = if (aFmt.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE))
                aFmt.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE) else 0
            val vBuf = ByteBuffer.allocateDirect(vMax.coerceIn(1 shl 20, 24 shl 20))
            val aBuf = ByteBuffer.allocateDirect(aMax.coerceIn(256 shl 10, 4 shl 20))
            val info = MediaCodec.BufferInfo()

            var vTime = vEx.sampleTime
            var aTime = aEx.sampleTime
            var lastPct = -1

            while (vTime >= 0 || aTime >= 0) {
                val takeVideo = when {
                    vTime < 0 -> false
                    aTime < 0 -> true
                    else -> vTime <= aTime
                }
                if (takeVideo) {
                    val size = vEx.readSampleData(vBuf, 0)
                    if (size < 0) {
                        Log.e(TAG, "video sample too large / read fail at $vTime")
                        return false
                    }
                    if (size > 0) {
                        info.set(
                            0, size, vTime,
                            if (vEx.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0)
                                MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                        )
                        muxer.writeSampleData(vOut, vBuf, info)
                    }
                    if (!vEx.advance()) vTime = -1 else vTime = vEx.sampleTime
                    if (vDurUs > 0) {
                        val pct = ((vEx.sampleTime.coerceAtLeast(0L)) * 100 / vDurUs).toInt()
                        if (pct != lastPct) {
                            lastPct = pct
                            onProgress(pct.coerceIn(0, 100))
                        }
                    }
                } else {
                    val size = aEx.readSampleData(aBuf, 0)
                    if (size < 0) {
                        Log.e(TAG, "audio sample too large / read fail at $aTime")
                        return false
                    }
                    if (size > 0) {
                        info.set(0, size, aTime, 0)
                        muxer.writeSampleData(aOut, aBuf, info)
                    }
                    if (!aEx.advance()) aTime = -1 else aTime = aEx.sampleTime
                    // 음성만 남은 꼬리 구간에서도 진행률이 멈춰 보이지 않게
                    if (vTime < 0) {
                        if (lastPct < 100) { lastPct = 100; onProgress(100) }
                    }
                }
            }

            muxer.stop()
            muxer.release()
            muxer = null

            val p = probe(out)
            ok = out.length() >= MIN_BYTES && p != null && p.hasVideo && p.hasAudio
            if (!ok) {
                Log.e(
                    TAG,
                    "mux 결과 검증 실패: size=${out.length()} probe=${p}"
                )
                out.delete()
            }
            return ok
        } catch (t: Throwable) {
            Log.e(TAG, "mux fail: ${t.message}", t)
            return false
        } finally {
            try { muxer?.release() } catch (_: Throwable) {}
            try { vEx?.release() } catch (_: Throwable) {}
            try { aEx?.release() } catch (_: Throwable) {}
            if (!ok) {
                try { if (out.exists()) out.delete() } catch (_: Throwable) {}
            }
        }
    }

    private fun firstTrackOf(ex: MediaExtractor, prefix: String): Int {
        for (i in 0 until ex.trackCount) {
            val mime = ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: continue
            if (mime.startsWith(prefix)) return i
        }
        return -1
    }
}
