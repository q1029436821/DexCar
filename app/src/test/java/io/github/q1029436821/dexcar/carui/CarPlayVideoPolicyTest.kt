package io.github.q1029436821.dexcar.carui

import org.junit.Assert.assertEquals
import org.junit.Test

class CarPlayVideoPolicyTest {
    @Test fun keepsPlanWhenCarPlayScreenOwned() {
        assertEquals(30, CarPlayVideoPolicy.encoderFpsCap(30, true))
        assertEquals(60, CarPlayVideoPolicy.encoderFpsCap(60, null))
    }

    @Test fun capsEncoderWhenScreenResourceReleased() {
        assertEquals(5, CarPlayVideoPolicy.encoderFpsCap(30, false))
        assertEquals(5, CarPlayVideoPolicy.encoderFpsCap(60, false))
        assertEquals(3, CarPlayVideoPolicy.encoderFpsCap(3, false))
        assertEquals(1, CarPlayVideoPolicy.encoderFpsCap(0, false))
        assertEquals(1, CarPlayVideoPolicy.encoderFpsCap(-1, true))
    }
}
