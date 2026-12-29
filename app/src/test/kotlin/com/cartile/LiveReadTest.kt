package com.cartile

import com.wearcommon.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/** Read-only check against the real HA (LAN): `CARTILE_LIVE=1 ./gradlew :app:testDebugUnitTest --tests '*LiveReadTest*' -i`. Skipped otherwise. */
class LiveReadTest {
    @Test fun readsTheCar() {
        assumeTrue(System.getenv("CARTILE_LIVE") == "1")
        val token = File(System.getProperty("user.home"), ".config/cartile/ha_token").readText().trim()
        val s = Car.parse(HaClient(listOf("http://192.168.0.10:8123"), token, UrlConnectionTransport).getStates(Car.wanted()))
        println("LIVE: $s")
        println("LIVE: " + Car.status(s, null, System.currentTimeMillis()))
    }
}
