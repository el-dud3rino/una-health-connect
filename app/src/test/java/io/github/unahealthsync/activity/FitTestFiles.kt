package io.github.unahealthsync.activity

import com.garmin.fit.BufferEncoder
import com.garmin.fit.DateTime
import com.garmin.fit.File
import com.garmin.fit.FileIdMesg
import com.garmin.fit.Fit
import com.garmin.fit.LapMesg
import com.garmin.fit.Manufacturer
import com.garmin.fit.RecordMesg
import com.garmin.fit.SessionMesg
import com.garmin.fit.Sport
import com.garmin.fit.SubSport
import java.time.Instant

/** Builds FIT files shaped like the ones the UNA apps write (see FitFiles-Structure.md). */
object FitTestFiles {
    const val SEMICIRCLES_PER_DEGREE = 2147483648.0 / 180.0

    /**
     * A run of [seconds] seconds with a record every second, two equal laps, GPS starting at
     * (lat, lon), HR 120 + (second % 40), speed 3 m/s, and session totals.
     */
    fun run(
        start: Instant,
        seconds: Int,
        sport: Sport = Sport.RUNNING,
        subSport: SubSport = SubSport.GENERIC,
        withGps: Boolean = true,
        lat: Double = 41.88,
        lon: Double = -87.63,
    ): ByteArray {
        val end = start.plusSeconds(seconds.toLong())
        val enc = BufferEncoder(Fit.ProtocolVersion.V2_0)

        enc.write(FileIdMesg().apply {
            setType(File.ACTIVITY)
            setManufacturer(Manufacturer.DEVELOPMENT)
            setTimeCreated(DateTime(start))
        })
        for (i in 0 until seconds) {
            enc.write(RecordMesg().apply {
                setTimestamp(DateTime(start.plusSeconds(i.toLong())))
                setHeartRate((120 + i % 40).toShort())
                setEnhancedSpeed(3.0f)
                setEnhancedAltitude(180f)
                if (withGps) {
                    setPositionLat(((lat + i * 1e-5) * SEMICIRCLES_PER_DEGREE).toInt())
                    setPositionLong((lon * SEMICIRCLES_PER_DEGREE).toInt())
                }
            })
        }
        val mid = start.plusSeconds(seconds / 2L)
        enc.write(lap(start, mid, seconds * 1.5f))
        enc.write(lap(mid, end, seconds * 1.5f))
        enc.write(SessionMesg().apply {
            setStartTime(DateTime(start))
            setTimestamp(DateTime(end))
            setTotalElapsedTime(seconds.toFloat())
            setTotalTimerTime(seconds.toFloat())
            setTotalDistance(seconds * 3.0f)
            setTotalCalories(seconds / 10)
            setTotalAscent(12)
            setSport(sport)
            setSubSport(subSport)
        })
        return enc.close()
    }

    private fun lap(s: Instant, e: Instant, meters: Float) = LapMesg().apply {
        setStartTime(DateTime(s))
        setTimestamp(DateTime(e))
        setTotalElapsedTime((e.epochSecond - s.epochSecond).toFloat())
        setTotalDistance(meters)
    }
}
