package com.brxdy22.zapp

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Screen keep-on: on until the page speaks (old servers keep the old always-on), then only while it plays. */
class KeepAwakeTest {
    @Test fun onUntilThePageSpeaks() = assertTrue(KeepAwake().keepOn)

    @Test fun followsThePage() {
        val k = KeepAwake()
        k.page(false); assertFalse(k.keepOn)
        k.page(true); assertTrue(k.keepOn)
        k.page(false); assertFalse(k.keepOn)
    }

    @Test fun newPageResets() {
        val k = KeepAwake()
        k.page(false)
        k.reset(); assertTrue(k.keepOn)
    }

    @Test fun nativePlayerKeepsOn() {
        val k = KeepAwake()
        k.page(false); k.native(true); assertTrue(k.keepOn)
        k.native(false); assertFalse(k.keepOn)
    }
}
