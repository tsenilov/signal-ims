package win.tshm.signalims.ui

import android.text.format.DateUtils
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import win.tshm.signalims.R
import win.tshm.signalims.localized
import win.tshm.signalims.control.CACHE_MS
import win.tshm.signalims.control.FRESH_MS

// A display-only clock. Wake at the next visible change, never poll the radio.
// A backwards clock adjustment cannot make an earlier check look fresh.
internal fun ageDelay(age: Long): Long {
    val interval = when {
        age < 0L -> return Long.MAX_VALUE
        age < DateUtils.HOUR_IN_MILLIS -> DateUtils.MINUTE_IN_MILLIS
        age < DateUtils.DAY_IN_MILLIS -> DateUtils.HOUR_IN_MILLIS
        else -> DateUtils.DAY_IN_MILLIS
    }
    return interval - age % interval
}

internal enum class ReadingAge { CURRENT, PREVIOUS, EXPIRED }

internal fun readingAge(age: Long, previousOnly: Boolean = false): ReadingAge = when {
    age !in 0L until CACHE_MS -> ReadingAge.EXPIRED
    previousOnly || age > FRESH_MS -> ReadingAge.PREVIOUS
    else -> ReadingAge.CURRENT
}

// Voice callbacks can advance the registration timestamp without reading
// the switches. Wake for whichever reading changes category first.
internal fun diagnosisDelay(voiceAge: Long, settingsAge: Long): Long {
    fun boundary(age: Long) = when (readingAge(age)) {
        ReadingAge.CURRENT -> FRESH_MS + 1 - age
        ReadingAge.PREVIOUS -> CACHE_MS - age
        ReadingAge.EXPIRED -> Long.MAX_VALUE
    }
    return minOf(ageDelay(voiceAge), boundary(voiceAge), boundary(settingsAge))
}

@Composable
internal fun checkClock(at: Long, settingsAt: Long? = null, historyAt: Long? = null): Long {
    val owner = LocalLifecycleOwner.current
    // The second read can arrive after this clock sampled voice and settings.
    var now by remember(at, settingsAt, historyAt) { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(at, settingsAt, historyAt, owner) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                val current = System.currentTimeMillis()
                now = current
                delay(if (settingsAt == null) ageDelay(current - at)
                    else diagnosisDelay(current - at, current - settingsAt))
            }
        }
    }
    return now
}

// Snapshot the seconds when the result opens. The existing clock wakes at minute boundaries.
internal fun checkedSeconds(elapsed: Long): Long? =
    (elapsed / 1000L).takeIf { elapsed in 5_000L until DateUtils.MINUTE_IN_MILLIS }

@Composable
internal fun CheckTime(at: Long, name: String? = null, now: Long = checkClock(at), precise: Boolean = false) {
    val age = remember(at, now, precise, LocalConfiguration.current.locales) {
        val seconds = checkedSeconds(now - at).takeIf { precise }
        when {
            now < at -> localized(R.string.no_fresh_result, "Нет свежих данных")
            seconds != null -> localized(R.string.checked_seconds, "Проверено $seconds с назад", seconds)
            now - at < DateUtils.MINUTE_IN_MILLIS -> localized(R.string.diagnosis_just_now, "только что")
            else -> DateUtils.getRelativeTimeSpanString(at, now, DateUtils.MINUTE_IN_MILLIS,
                DateUtils.FORMAT_ABBREV_RELATIVE).toString()
        }
    }
    val label = listOfNotNull(name, sampleTime(at), age).joinToString(" · ")
    Text(label, Modifier.testTag("checkTime"),
        style = if (name == null) MaterialTheme.typography.bodySmall else MaterialTheme.typography.labelLarge,
        color = LocalContentColor.current.copy(alpha = .82f))
}
