package works.karma.livenotes.companion.record

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter

/** What the UI needs to know about a running recording. Written only by [RecordingService]. */
object Recording {
    data class Active(val itemId: String, val startedElapsed: Long)

    internal val activeState = MutableStateFlow<Active?>(null)
    val active: StateFlow<Active?> = activeState

    /** Input level 0…1, updated ten times a second while recording. */
    internal val levelState = MutableStateFlow(0f)
    val level: StateFlow<Float> = levelState

    /** Set when starting failed (mic busy, no permission); the UI shows it once and clears it. */
    val startFailed = MutableStateFlow(false)

    private val RFC3339: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssXXX")

    /** RFC 3339 with offset and seconds, e.g. `2026-12-04T10:12:00+01:00`. */
    fun rfc3339(time: OffsetDateTime): String = time.format(RFC3339)

    /** MediaRecorder.maxAmplitude (0…32767) to a 0…1 level on a log scale (≈ -60…0 dBFS). */
    fun levelOf(amplitude: Int): Float {
        if (amplitude <= 0) return 0f
        val db = 20 * kotlin.math.log10(amplitude / 32767.0)
        return ((db + 60) / 60).toFloat().coerceIn(0f, 1f)
    }
}
