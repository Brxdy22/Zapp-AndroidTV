package com.brxdy22.zapp

import androidx.media3.common.PlaybackException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 0.9.3: only engine / device faults count for the native 3-in-24 h auto-off. */
class NpFailsTest {
    private fun n(c: Int): String = PlaybackException.getErrorCodeName(c)
    /** The path NativePlayer takes for a plain PlaybackException (no IOException cause, data arrived). */
    private fun counts(c: Int, io: Boolean = false, noData: Boolean = false) = NpFails.counts(NpFails.code(c), n(c), io, noData)

    @Test fun codeNames() {
        // our classifier keys on Media3's own names: guard against a rename
        assertEquals("ERROR_CODE_IO_BAD_HTTP_STATUS", n(PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS))
        assertEquals("ERROR_CODE_DECODER_INIT_FAILED", n(PlaybackException.ERROR_CODE_DECODER_INIT_FAILED))
        assertEquals("ERROR_CODE_AUDIO_TRACK_INIT_FAILED", n(PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED))
        assertEquals("ERROR_CODE_PARSING_CONTAINER_MALFORMED", n(PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED))
        assertEquals("ERROR_CODE_BEHIND_LIVE_WINDOW", n(PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW))
    }

    @Test fun shortCodes() {
        assertEquals("behind_live", NpFails.code(PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW))
        assertEquals("network", NpFails.code(PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED))
        assertEquals("network", NpFails.code(PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT))
        assertEquals("source", NpFails.code(PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS))
        assertEquals("parse", NpFails.code(PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED))
        assertEquals("unsupported", NpFails.code(PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED))
        assertEquals("unsupported", NpFails.code(PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES))
        assertEquals("decoder", NpFails.code(PlaybackException.ERROR_CODE_DECODER_INIT_FAILED))
        assertEquals("audio", NpFails.code(PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED))
        assertEquals("unknown", NpFails.code(PlaybackException.ERROR_CODE_UNSPECIFIED))
    }

    @Test fun engineCounts() {
        listOf(
            PlaybackException.ERROR_CODE_DECODER_INIT_FAILED, PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
            PlaybackException.ERROR_CODE_DECODING_FAILED, PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
            PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
            PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED, PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED,
            PlaybackException.ERROR_CODE_VIDEO_FRAME_PROCESSOR_INIT_FAILED, PlaybackException.ERROR_CODE_VIDEO_FRAME_PROCESSING_FAILED,
            PlaybackException.ERROR_CODE_UNSPECIFIED, PlaybackException.ERROR_CODE_FAILED_RUNTIME_CHECK,
            PlaybackException.ERROR_CODE_TIMEOUT, PlaybackException.ERROR_CODE_DRM_SCHEME_UNSUPPORTED,
        ).forEach { assertTrue(n(it), counts(it)) }
    }

    @Test fun sourceNeverCounts() {
        listOf(
            PlaybackException.ERROR_CODE_IO_UNSPECIFIED, PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT, PlaybackException.ERROR_CODE_IO_INVALID_HTTP_CONTENT_TYPE,
            PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS, PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND,
            PlaybackException.ERROR_CODE_IO_NO_PERMISSION, PlaybackException.ERROR_CODE_IO_CLEARTEXT_NOT_PERMITTED,
            PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE,
            PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED, PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED,
            PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED, PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED,
            PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW, PlaybackException.ERROR_CODE_REMOTE_ERROR,
            PlaybackException.ERROR_CODE_DRM_LICENSE_ACQUISITION_FAILED, PlaybackException.ERROR_CODE_DRM_CONTENT_ERROR,
        ).forEach { assertFalse(n(it), counts(it)) }
    }

    @Test fun ourCodes() {
        // http (4xx / 5xx incl. 502 / 503 server reasons), origin refused, disabled, stuck: never
        assertFalse(NpFails.counts("http", "ERROR_CODE_IO_BAD_HTTP_STATUS"))
        assertFalse(NpFails.counts("origin", "ERROR_CODE_IO_NO_PERMISSION"))
        assertFalse(NpFails.counts("stuck", "STUCK"))
        assertFalse(NpFails.counts("disabled", ""))
        // old one-arg calls still classify by our code
        assertTrue(NpFails.counts("decoder")); assertTrue(NpFails.counts("audio")); assertTrue(NpFails.counts("unknown"))
        assertFalse(NpFails.counts("source")); assertFalse(NpFails.counts("parse"))
    }

    @Test fun sourceContextWins() {
        // an IOException in the cause chain or no data / a failed load on this item: never, whatever the code
        assertFalse(counts(PlaybackException.ERROR_CODE_DECODER_INIT_FAILED, io = true))
        assertFalse(counts(PlaybackException.ERROR_CODE_UNSPECIFIED, io = true))
        assertFalse(counts(PlaybackException.ERROR_CODE_DECODING_FAILED, noData = true))
        assertFalse(counts(PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED, noData = true))
    }

    @Test fun ruleUnchanged() {
        val h = 3600_000L
        var s: String? = null
        repeat(2) { s = NpFails.add(s, (1_000 + it) * h) }
        assertFalse(NpFails.tripped(s, 1_001 * h))
        s = NpFails.add(s, 1_002 * h); assertTrue(NpFails.tripped(s, 1_002 * h))
    }
}
