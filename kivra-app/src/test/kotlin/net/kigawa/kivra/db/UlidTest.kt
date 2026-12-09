package net.kigawa.kivra.db

import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class UlidTest {
    private val crockford = Regex("^[0-9A-HJKMNP-TV-Z]{26}$")

    private fun clockAt(epochMillis: Long): Clock =
        Clock.fixed(Instant.ofEpochMilli(epochMillis), ZoneOffset.UTC)

    @Test
    fun generatesCrockfordBase32Of26Chars() {
        val id = Ulid.generate(clockAt(1_700_000_000_000L))

        assertEquals(26, id.length)
        assertTrue(crockford.matches(id), "unexpected ULID: $id")
    }

    @Test
    fun sameFixedTimeProducesSameTimePrefix() {
        val clock = clockAt(1_700_000_000_000L)

        val first = Ulid.generate(clock)
        val second = Ulid.generate(clock)

        assertEquals(first.substring(0, 10), second.substring(0, 10))
    }

    @Test
    fun laterTimeSortsAfterEarlierTimeByTimePrefix() {
        val earlier = Ulid.generate(clockAt(1_700_000_000_000L))
        val later = Ulid.generate(clockAt(1_700_000_001_000L))

        assertTrue(later.substring(0, 10).compareTo(earlier.substring(0, 10)) > 0)
    }

    @Test
    fun sameTimeGeneratesDistinctValues() {
        val clock = clockAt(1_700_000_000_000L)

        val ids = (1..100).map { Ulid.generate(clock) }.toSet()

        assertEquals(100, ids.size)
    }
}
