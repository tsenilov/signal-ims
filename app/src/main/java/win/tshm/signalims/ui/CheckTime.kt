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

@Composable
internal fun CheckTime(at: Long, name: String? = null) {
    val owner = LocalLifecycleOwner.current
    var now by remember(at) { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(at, owner) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                val current = System.currentTimeMillis()
                now = current
                delay(ageDelay(current - at))
            }
        }
    }
    val age = remember(at, now, LocalConfiguration.current.locales) {
        when {
            now < at -> localized(R.string.no_fresh_result, "Нет свежих данных")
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
