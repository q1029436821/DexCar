package io.github.q1029436821.dexcar.navigation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BaiduNavigationParserTest {
    @Test fun parsesBaiduTurnNotificationText() {
        val cue = AmapNotificationParser.parse(listOf("百度地图导航", "300米后左转进入中山路"), true)
        assertEquals(1, cue?.maneuver)
        assertEquals(300L, cue?.distanceMeters)
    }

    @Test fun parsesBaiduArrivalAndIgnoresNonNavigationPromo() {
        assertEquals(2, AmapNotificationParser.parse(listOf("已到达目的地"), true)?.state)
        assertNull(AmapNotificationParser.parse(listOf("百度地图导航", "周末出游领优惠券"), false))
    }
}
