package com.brxdy22.zapp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Launcher deep links: only the exact shapes map to a web route (no other app can steer the WebView). */
class DeepLinkTest {
    @Test fun maps() {
        assertEquals("#/vod/movie/12/play", routeOf("zapp://vod/movie/12/play"))
        assertEquals("#/vod/episode/70/play", routeOf("zapp://vod/episode/70/play"))
        assertEquals("#/live/3", routeOf("zapp://live/3"))
        assertEquals("#/live", routeOf("zapp://live"))
        assertEquals("#/live/3/full", routeOf("zapp://live/3/full"))           // 0.9.5 rows: full screen at once
        assertEquals("#/live/123456789/full", routeOf("zapp://live/123456789/full"))
    }

    @Test fun refuses() {
        for (u in listOf(null, "", "http://evil/x", "zapp://vod/series/1/play", "zapp://vod/movie/x/play",
                "zapp://vod/movie/1/play?u=http://evil", "zapp://live/1/../settings", "zapp://settings",
                "zapp://vod/movie/1/play#/settings", "javascript:alert(1)",
                "zapp://live/1/full/x", "zapp://live/abc/full", "zapp://live/1/fullx", "zapp://live/full",
                "zapp://live//full", "zapp://live/1234567890/full", "zapp://live/1/full?x=1", "zapp://live/1/FULL",
                "http://live/1/full", "https://host/#/live/1/full", "zapp://vod/movie/1/play/full")) assertNull(u, routeOf(u))
    }
}
