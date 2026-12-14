package com.brxdy22.zapp

import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Remote media keys go to the page as the DOM key names the web players handle (vodkeys.js). */
class MediaKeyTest {
    @Test fun names() {
        assertEquals("MediaPlayPause", mediaKeyName(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE))
        assertEquals("MediaPlay", mediaKeyName(KeyEvent.KEYCODE_MEDIA_PLAY))
        assertEquals("MediaPause", mediaKeyName(KeyEvent.KEYCODE_MEDIA_PAUSE))
        assertEquals("MediaFastForward", mediaKeyName(KeyEvent.KEYCODE_MEDIA_FAST_FORWARD))
        assertEquals("MediaRewind", mediaKeyName(KeyEvent.KEYCODE_MEDIA_REWIND))
        assertEquals("MediaTrackNext", mediaKeyName(KeyEvent.KEYCODE_MEDIA_NEXT))
        assertEquals("MediaTrackPrevious", mediaKeyName(KeyEvent.KEYCODE_MEDIA_PREVIOUS))
    }

    @Test fun othersPassThrough() {
        for (k in listOf(KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER,
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_MEDIA_STOP, 0)) assertNull(mediaKeyName(k))
    }

    @Test fun js() {
        val d = keyJs("MediaRewind", true, false)
        assertTrue(d, d.contains("'keydown'") && d.contains("key:'MediaRewind'") && d.contains("repeat:false"))
        val u = keyJs("MediaRewind", false, true)
        assertTrue(u, u.contains("'keyup'") && u.contains("repeat:true"))
    }
}
