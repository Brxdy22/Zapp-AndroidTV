package com.brxdy22.zapp

import android.content.Context
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap

/**
 * 0.8.3: night mode + A/V delay as one Media3 AudioProcessor (PCM 16-bit / float only; any other
 * encoding = inactive). Active for every PCM play so a live switch needs no sink rebuild; off + 0 ms = one copy.
 */
class NpFx : BaseAudioProcessor() {
    val dsp = NpDsp()

    override fun onConfigure(f: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        val fl = f.encoding == C.ENCODING_PCM_FLOAT
        if ((f.encoding != C.ENCODING_PCM_16BIT && !fl) || f.channelCount <= 0 || f.sampleRate <= 0) return AudioProcessor.AudioFormat.NOT_SET
        dsp.configure(f.sampleRate, f.channelCount, fl)
        return f
    }

    override fun queueInput(b: ByteBuffer) {
        val n = b.remaining()
        if (n == 0) return
        val out = replaceOutputBuffer(n) // reused unless it grows
        dsp.process(b, out)
        out.flip()
    }

    override fun onFlush() { dsp.flush() }

    override fun onReset() { dsp.reset() }
}

/**
 * Sink wrapper: when [forcePcm] says so for a bitstream format, passthrough is refused so MediaCodecAudioRenderer
 * decodes to PCM (then NpFx can work). [forcePcm] must only say yes when a decoder exists (see [NpAudio.decodable]).
 */
class NpSink(inner: AudioSink, private val forcePcm: (Format) -> Boolean) : ForwardingAudioSink(inner) {
    override fun getFormatSupport(f: Format): Int {
        if (f.sampleMimeType != MimeTypes.AUDIO_RAW && forcePcm(f)) return AudioSink.SINK_FORMAT_UNSUPPORTED
        return super.getFormatSupport(f)
    }
    override fun supportsFormat(f: Format): Boolean = getFormatSupport(f) != AudioSink.SINK_FORMAT_UNSUPPORTED
}

/** Renderers factory: default renderers, audio sink = NpSink(DefaultAudioSink with NpFx before Sonic). */
class NpRenderers(ctx: Context, private val fx: NpFx, private val forcePcm: (Format) -> Boolean) : DefaultRenderersFactory(ctx) {
    override fun buildAudioSink(context: Context, enableFloatOutput: Boolean, enableAudioTrackPlaybackParams: Boolean): AudioSink =
        NpSink(
            DefaultAudioSink.Builder(context)
                .setEnableFloatOutput(enableFloatOutput)
                .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                .setAudioProcessorChain(DefaultAudioSink.DefaultAudioProcessorChain(fx))
                .build(),
            forcePcm,
        )
}

object NpAudio {
    private val dec = ConcurrentHashMap<String, Boolean>()

    /** True when a MediaCodec decoder (incl. Media3's alternative mime, e.g. E-AC-3 JOC -> E-AC-3) takes f. Cached per mime. */
    fun decodable(f: Format?): Boolean {
        val m = f?.sampleMimeType ?: return false
        if (m == MimeTypes.AUDIO_RAW) return true
        return dec.getOrPut(m) {
            try { MediaCodecUtil.getDecoderInfosSoftMatch(MediaCodecSelector.DEFAULT, f, false, false).isNotEmpty() }
            catch (_: Exception) { false }
        }
    }
}
