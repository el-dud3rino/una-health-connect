package io.github.unahealthsync.activity

import com.garmin.fit.Sport
import com.garmin.fit.SubSport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.Instant

class FitActivityParserTest {
    private val start = Instant.parse("2026-12-08T13:00:00Z")

    @Test
    fun parsesSessionTotalsLapsAndSamples() {
        val a = FitActivityParser.parse(FitTestFiles.run(start, 600))
        assertEquals(Sport.RUNNING, a.sport)
        assertEquals(SubSport.GENERIC, a.subSport)
        assertEquals(start, a.start)
        assertEquals(start.plusSeconds(600), a.end)
        assertEquals(1800.0, a.distanceMeters!!, 0.01)
        assertEquals(60, a.totalCalories)
        assertEquals(12, a.ascentMeters)
        assertEquals(2, a.laps.size)
        assertEquals(600, a.samples.size)

        val first = a.samples.first()
        assertEquals(start, first.time)
        assertEquals(120, first.heartRate)
        assertEquals(3.0, first.speedMps!!, 0.001)
        assertEquals(41.88, first.latitude!!, 1e-6)
        assertEquals(-87.63, first.longitude!!, 1e-6)
        assertEquals(180.0, first.altitudeMeters!!, 0.5)
    }

    @Test
    fun noGpsGivesNullCoordinates() {
        val a = FitActivityParser.parse(FitTestFiles.run(start, 60, sport = Sport.TRAINING, withGps = false))
        assertNull(a.samples.first().latitude)
        assertEquals(Sport.TRAINING, a.sport)
    }

    @Test(expected = FitParseException::class)
    fun truncatedFileIsRejected() {
        // A file still being recorded has no valid CRC yet.
        val bytes = FitTestFiles.run(start, 120)
        FitActivityParser.parse(bytes.copyOf(bytes.size - 50))
    }

    @Test(expected = FitParseException::class)
    fun garbageIsRejected() {
        FitActivityParser.parse(ByteArray(100) { it.toByte() })
    }
}
