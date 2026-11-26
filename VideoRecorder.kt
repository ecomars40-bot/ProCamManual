package app.procam

import android.content.ContentValues
import android.content.Context
import android.media.AudioDeviceInfo
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.view.Surface
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class AudioCfg(val source: Int, val bitrate: Int, val rate: Int, val stereo: Boolean, val device: AudioDeviceInfo?)

/** Wraps MediaRecorder with a Surface source and saves into Movies/ProCamManual via MediaStore. */
class VideoRecorder(private val ctx: Context) {
    private var mr: MediaRecorder? = null
    private var uri: Uri? = null
    private var pfd: ParcelFileDescriptor? = null

    fun prepare(w: Int, h: Int, fps: Int, bitrate: Int, hevc: Boolean, audio: AudioCfg?): Surface {
        val resolver = ctx.contentResolver
        val name = "PROCAM_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".mp4"
        val cv = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, name)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/ProCamManual")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val u = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, cv)
            ?: throw IllegalStateException("Cannot create output file")
        uri = u
        pfd = resolver.openFileDescriptor(u, "rw")

        val m = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(ctx) else MediaRecorder()
        if (audio != null) {
            m.setAudioSource(when (audio.source) {
                1 -> MediaRecorder.AudioSource.MIC
                2 -> MediaRecorder.AudioSource.UNPROCESSED
                else -> MediaRecorder.AudioSource.CAMCORDER
            })
            audio.device?.let { try { m.setPreferredDevice(it) } catch (e: Exception) { } }
        }
        m.setVideoSource(MediaRecorder.VideoSource.SURFACE)
        m.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
        m.setVideoEncoder(if (hevc) MediaRecorder.VideoEncoder.HEVC else MediaRecorder.VideoEncoder.H264)
        if (audio != null) {
            m.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            m.setAudioChannels(if (audio.stereo) 2 else 1)
            m.setAudioEncodingBitRate(audio.bitrate)
            m.setAudioSamplingRate(audio.rate)
        }
        m.setVideoSize(w, h)
        m.setVideoFrameRate(fps)
        m.setVideoEncodingBitRate(bitrate)
        m.setOutputFile(pfd!!.fileDescriptor)
        m.prepare()
        mr = m
        return m.surface
    }

    fun start() { mr?.start() }

    /** Peak amplitude (0..32767) since the previous call. Real value from the audio input. */
    fun maxAmplitude(): Int = try { mr?.maxAmplitude ?: 0 } catch (e: Exception) { 0 }

    /** Returns the saved file's Uri, or null if nothing valid was recorded. */
    fun stop(): Uri? {
        var ok = true
        try { mr?.stop() } catch (e: RuntimeException) { ok = false }
        try { mr?.release() } catch (e: Exception) { }
        mr = null
        try { pfd?.close() } catch (e: Exception) { }
        pfd = null
        val u = uri ?: return null
        uri = null
        return if (ok) {
            val cv = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
            ctx.contentResolver.update(u, cv, null, null)
            u
        } else {
            try { ctx.contentResolver.delete(u, null, null) } catch (e: Exception) { }
            null
        }
    }
}
