package fr.amnconseil.vigilis

import android.annotation.SuppressLint
import android.media.*
import android.media.projection.MediaProjection
import android.os.Bundle
import android.view.Surface
import java.io.FileDescriptor
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Encodeur d'écran : vidéo H.264 (surface) + audio AAC (son interne et/ou micro, mixés) → MP4.
 * Gère la pause/reprise sans trou dans la vidéo.
 */
class ScreenEncoder(
    w: Int, h: Int, fps: Int, bitrate: Int, fd: FileDescriptor,
    projection: MediaProjection?, internal: Boolean, mic: Boolean,
    private val onFatal: () -> Unit = {}
) {
    private val venc: MediaCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
    val surface: Surface
    private var aenc: MediaCodec? = null
    private var internalRec: AudioRecord? = null
    private var micRec: AudioRecord? = null
    private val muxer = MediaMuxer(fd, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
    private val lock = Object()
    private var vTrack = -1; private var aTrack = -1
    private var muxStarted = false
    private var wroteVideo = false
    private var lastV = -1L; private var lastA = -1L
    @Volatile private var running = true
    @Volatile var paused = false; private set
    @Volatile private var fatalFired = false
    private fun fatal() { if (!fatalFired) { fatalFired = true; try { onFatal() } catch (_: Exception) {} } }
    @Volatile private var pausedTotalUs = 0L
    private var pauseStartUs = 0L
    private val threads = mutableListOf<Thread>()
    private val rate = 44100

    init {
        val vf = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 1_000_000L / fps)
        }
        venc.configure(vf, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        surface = venc.createInputSurface()
        if (internal || mic) try { setupAudio(projection, internal, mic) } catch (e: Exception) { releaseAudio() }
    }

    val hasAudio get() = aenc != null

    @SuppressLint("MissingPermission")
    private fun setupAudio(projection: MediaProjection?, internal: Boolean, mic: Boolean) {
        val fmt = AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(rate)
            .setChannelMask(AudioFormat.CHANNEL_IN_MONO).build()
        val buf = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT) * 4
        if (internal && projection != null) {
            val cfg = AudioPlaybackCaptureConfiguration.Builder(projection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN).build()
            internalRec = AudioRecord.Builder().setAudioFormat(fmt).setBufferSizeInBytes(buf)
                .setAudioPlaybackCaptureConfig(cfg).build().takeIf { it.state == AudioRecord.STATE_INITIALIZED }
        }
        if (mic) micRec = AudioRecord.Builder().setAudioSource(MediaRecorder.AudioSource.MIC).setAudioFormat(fmt)
            .setBufferSizeInBytes(buf).build().takeIf { it.state == AudioRecord.STATE_INITIALIZED }
        if (internalRec == null && micRec == null) return
        val af = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, rate, 1).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, 128_000)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
        }
        aenc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).apply {
            configure(af, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        }
    }

    private fun releaseAudio() {
        try { internalRec?.release() } catch (_: Exception) {}
        try { micRec?.release() } catch (_: Exception) {}
        try { aenc?.release() } catch (_: Exception) {}
        internalRec = null; micRec = null; aenc = null
    }

    fun start() {
        venc.start()
        aenc?.start()
        internalRec?.startRecording(); micRec?.startRecording()
        threads += Thread(::videoLoop, "vigilis-v").apply { start() }
        if (aenc != null) threads += Thread(::audioLoop, "vigilis-a").apply { start() }
    }

    private fun nowUs() = System.nanoTime() / 1000

    fun pause() { if (!paused) { pauseStartUs = nowUs(); paused = true } }

    fun resume() {
        if (!paused) return
        pausedTotalUs += nowUs() - pauseStartUs
        paused = false
        requestSync()
    }

    private fun requestSync() = try {
        venc.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) })
    } catch (_: Exception) {}

    private fun maybeStart() {
        if (!muxStarted && vTrack >= 0 && (aenc == null || aTrack >= 0)) {
            muxer.start(); muxStarted = true; requestSync()
        }
    }

    private fun write(video: Boolean, buf: ByteBuffer, info: MediaCodec.BufferInfo) {
        synchronized(lock) {
            if (!muxStarted) return
            val last = if (video) lastV else lastA
            if (info.presentationTimeUs <= last) info.presentationTimeUs = last + 1
            if (video) lastV = info.presentationTimeUs else lastA = info.presentationTimeUs
            buf.position(info.offset); buf.limit(info.offset + info.size)
            muxer.writeSampleData(if (video) vTrack else aTrack, buf, info)
            if (video) wroteVideo = true
        }
    }

    private fun videoLoop() {
        val info = MediaCodec.BufferInfo()
        try {
            while (true) {
                val idx = venc.dequeueOutputBuffer(info, 10_000)
                if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    synchronized(lock) { vTrack = muxer.addTrack(venc.outputFormat); maybeStart() }
                } else if (idx >= 0) {
                    val buf = venc.getOutputBuffer(idx)
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) info.size = 0
                    if (buf != null && info.size > 0 && !paused) {
                        info.presentationTimeUs -= pausedTotalUs
                        write(true, buf, info)
                    }
                    venc.releaseOutputBuffer(idx, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                } else if (!running && idx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    // attend l'EOS
                }
            }
        } catch (e: Exception) { fatal() }
    }

    private fun audioLoop() {
        val enc = aenc ?: return
        val n = 1024
        val a = ShortArray(n); val b = ShortArray(n); val mix = ShortArray(n)
        val info = MediaCodec.BufferInfo()
        var eosSent = false
        try {
            while (true) {
                if (!eosSent) {
                    val inIdx = enc.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {
                        if (!running) {
                            enc.queueInputBuffer(inIdx, 0, 0, nowUs() - pausedTotalUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            eosSent = true
                        } else {
                            val r1 = internalRec?.read(a, 0, n) ?: 0
                            val r2 = micRec?.read(b, 0, if (internalRec != null) r1.coerceAtLeast(1) else n) ?: 0
                            val count = maxOf(r1, r2, 0)
                            for (i in 0 until count) {
                                val s = (if (i < r1) a[i].toInt() else 0) + (if (i < r2) b[i].toInt() else 0)
                                mix[i] = s.coerceIn(-32768, 32767).toShort()
                            }
                            val pts = nowUs() - pausedTotalUs - count * 1_000_000L / rate
                            if (paused || count <= 0) enc.queueInputBuffer(inIdx, 0, 0, pts, 0)
                            else {
                                val ib = enc.getInputBuffer(inIdx)!!
                                ib.clear(); ib.order(ByteOrder.nativeOrder())
                                ib.asShortBuffer().put(mix, 0, count)
                                enc.queueInputBuffer(inIdx, 0, count * 2, pts, 0)
                            }
                        }
                    }
                }
                while (true) {
                    val idx = enc.dequeueOutputBuffer(info, 0)
                    if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        synchronized(lock) { aTrack = muxer.addTrack(enc.outputFormat); maybeStart() }
                    } else if (idx >= 0) {
                        val buf = enc.getOutputBuffer(idx)
                        if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) info.size = 0
                        if (buf != null && info.size > 0) write(false, buf, info)
                        enc.releaseOutputBuffer(idx, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                    } else break
                }
            }
        } catch (e: Exception) { fatal() }
    }

    /** Bloquant (≤ 3 s). Retourne true si une vidéo exploitable a été écrite. */
    fun stop(): Boolean {
        running = false
        try { venc.signalEndOfInputStream() } catch (_: Exception) {}
        threads.forEach { it.join(3000) }
        try { venc.stop() } catch (_: Exception) {}
        venc.release()
        try { internalRec?.stop(); micRec?.stop(); aenc?.stop() } catch (_: Exception) {}
        releaseAudio()
        surface.release()
        var ok: Boolean
        synchronized(lock) {
            ok = muxStarted && wroteVideo
            try { if (muxStarted) muxer.stop() } catch (_: Exception) { ok = false }
            try { muxer.release() } catch (_: Exception) {}
        }
        return ok
    }
}
