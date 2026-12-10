package io.github.unahealthsync.activity

import com.garmin.fit.Decode
import com.garmin.fit.FitRuntimeException
import com.garmin.fit.LapMesgListener
import com.garmin.fit.MesgBroadcaster
import com.garmin.fit.RecordMesgListener
import com.garmin.fit.SessionMesgListener
import com.garmin.fit.Sport
import com.garmin.fit.SubSport
import java.io.ByteArrayInputStream
import java.time.Instant

/** An activity read from a UNA watch .fit file, in plain units. */
data class ParsedActivity(
    val sport: Sport,
    val subSport: SubSport,
    val start: Instant,
    val end: Instant,
    val distanceMeters: Double?,
    val totalCalories: Int?,
    val ascentMeters: Int?,
    val laps: List<ParsedLap>,
    val samples: List<ParsedSample>,
)

data class ParsedLap(val start: Instant, val end: Instant, val distanceMeters: Double?)

/** One per-second record. Any field the watch didn't record is null. */
data class ParsedSample(
    val time: Instant,
    val heartRate: Int?,
    val speedMps: Double?,
    val latitude: Double?,
    val longitude: Double?,
    val altitudeMeters: Double?,
)

class FitParseException(message: String) : Exception(message)

/**
 * Decodes an activity .fit file with Garmin's FIT SDK.
 *
 * Message layout written by the UNA apps: una-sdk/Docs/FitFiles-Structure.md. Timestamps
 * are UTC (the watch keeps its clock in UTC). Developer fields (battery, HR source) are ignored.
 */
object FitActivityParser {

    private const val SEMICIRCLES_TO_DEGREES = 180.0 / 2147483648.0 // 2^31

    /**
     * @throws FitParseException if the file is incomplete (for example still being recorded),
     *         corrupt, or has no session.
     */
    fun parse(bytes: ByteArray): ParsedActivity {
        // The SDK returns false for a bad CRC but throws for a file that is cut short.
        val intact = try {
            Decode().checkFileIntegrity(ByteArrayInputStream(bytes))
        } catch (e: FitRuntimeException) {
            false
        }
        if (!intact) throw FitParseException("FIT file failed its integrity check (incomplete or corrupt)")

        val sessions = mutableListOf<com.garmin.fit.SessionMesg>()
        val laps = mutableListOf<ParsedLap>()
        val samples = mutableListOf<ParsedSample>()

        val broadcaster = MesgBroadcaster(Decode())
        broadcaster.addListener(SessionMesgListener { sessions += it })
        broadcaster.addListener(LapMesgListener { lap ->
            val start = lap.startTime?.date?.toInstant()
            val end = lap.timestamp?.date?.toInstant()
            if (start != null && end != null && end.isAfter(start)) {
                laps += ParsedLap(start, end, lap.totalDistance?.toDouble())
            }
        })
        broadcaster.addListener(RecordMesgListener { r ->
            val time = r.timestamp?.date?.toInstant() ?: return@RecordMesgListener
            val lat: Int? = r.positionLat
            val lon: Int? = r.positionLong
            // 0,0 is what an unset position looks like.
            val fix = if (lat != null && lon != null && !(lat == 0 && lon == 0)) lat to lon else null
            samples += ParsedSample(
                time = time,
                heartRate = r.heartRate?.toInt()?.takeIf { it > 0 },
                speedMps = (r.enhancedSpeed ?: r.speed)?.toDouble(),
                latitude = fix?.let { it.first * SEMICIRCLES_TO_DEGREES },
                longitude = fix?.let { it.second * SEMICIRCLES_TO_DEGREES },
                altitudeMeters = (r.enhancedAltitude ?: r.altitude)?.toDouble(),
            )
        })
        try {
            broadcaster.run(ByteArrayInputStream(bytes))
        } catch (e: FitRuntimeException) {
            throw FitParseException("FIT decode failed: ${e.message}")
        }

        val session = sessions.firstOrNull() ?: throw FitParseException("FIT file has no session")
        val start = session.startTime?.date?.toInstant()
            ?: samples.firstOrNull()?.time
            ?: throw FitParseException("Session has no start time")
        val end = session.timestamp?.date?.toInstant()
            ?: session.totalElapsedTime?.let { start.plusMillis((it * 1000).toLong()) }
            ?: samples.lastOrNull()?.time
            ?: throw FitParseException("Session has no end time")
        if (!end.isAfter(start)) throw FitParseException("Session ends before it starts")

        return ParsedActivity(
            sport = session.sport ?: Sport.GENERIC,
            subSport = session.subSport ?: SubSport.GENERIC,
            start = start,
            end = end,
            distanceMeters = session.totalDistance?.toDouble()?.takeIf { it > 0 },
            totalCalories = session.totalCalories?.takeIf { it > 0 },
            ascentMeters = session.totalAscent?.takeIf { it > 0 },
            laps = laps.sortedBy { it.start },
            samples = samples.sortedBy { it.time },
        )
    }
}
