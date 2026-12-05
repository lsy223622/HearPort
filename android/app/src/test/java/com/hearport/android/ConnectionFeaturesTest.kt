package com.hearport.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ConnectionFeaturesTest {
    @Test fun automationAcceptsOnlyDeclaredRoutesAndArguments() {
        assertEquals(ConnectionAction.Connect(RouteMode.Automatic), ConnectionAction.parse("hearport://connect"))
        assertEquals(ConnectionAction.Connect(RouteMode.Usb), ConnectionAction.parse("hearport://connect?route=usb"))
        assertEquals(ConnectionAction.Status, ConnectionAction.parse("hearport://status"))
        listOf("hearport://connect?route=usb&route=network", "hearport://connect?pin=123456",
            "hearport://connect?host=other", "hearport://connect#usb", "hearport://user@connect",
            "hearport://connect/", "https://connect", "hearport://status?route=usb").forEach {
            assertNull(it, ConnectionAction.parse(it))
        }
    }

    @Test fun steadyHighRttIsStableAndMissingRepliesLowerStability() {
        val tracker = LinkTiming()
        tracker.record(0, 80_000_000)
        tracker.record(2_000_000_000, 84_000_000)
        assertEquals(LinkStability.Unknown, tracker.status(2_000_000_000).stability)
        tracker.record(4_000_000_000, 82_000_000)
        assertEquals(LinkStability.Stable, tracker.status(4_000_000_000).stability)
        assertEquals(LinkStability.Poor, tracker.status(11_000_000_000).stability)
        assertNull(tracker.status(17_000_000_000).latestMs)
    }
}
