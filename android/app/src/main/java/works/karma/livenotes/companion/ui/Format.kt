package works.karma.livenotes.companion.ui

import android.content.Context
import android.text.format.DateUtils
import java.time.OffsetDateTime
import java.time.format.DateTimeParseException

/** "4 Dec 2026, 10:12" in the phone's language; null if the server sent no usable date. */
fun formatCreated(context: Context, created: String?): String? {
    val millis = try {
        OffsetDateTime.parse(created ?: return null).toInstant().toEpochMilli()
    } catch (_: DateTimeParseException) {
        return null
    }
    return formatMillis(context, millis)
}

fun formatMillis(context: Context, millis: Long): String = DateUtils.formatDateTime(
    context,
    millis,
    DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_ABBREV_MONTH,
)

fun formatTime(context: Context, millis: Long): String =
    DateUtils.formatDateTime(context, millis, DateUtils.FORMAT_SHOW_TIME)

/** 75 s → "1:15", 3725 s → "1:02:05". */
fun formatDuration(seconds: Long): String {
    val h = seconds / 3600
    val m = (seconds % 3600) / 60
    val s = seconds % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
}
