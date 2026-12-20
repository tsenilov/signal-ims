package win.tshm.signalims.control

import android.os.PersistableBundle

// Use the same canonical spelling as Android's carrier_config dump. In particular
// a String containing "[1, 2]" must never pass as an IntArray on readback.
@Suppress("DEPRECATION")
internal fun PersistableBundle.carrierValue(key: String): String? {
    val raw = get(key) ?: return null
    return when {
        key == NR_MODES || key == NR_THRESHOLDS -> (raw as? IntArray)?.contentToString()
        key.endsWith("_bool") -> (raw as? Boolean)?.toString()
        key.endsWith("_int") -> (raw as? Int)?.toString()
        key.endsWith("_string") -> raw as? String
        else -> null
    } ?: error("Unexpected carrier value type")
}

internal fun parseProfileArray(key: String, text: String): IntArray {
    require(text.length in 3..32 && text.startsWith('[') && text.endsWith(']'))
    val items = text.substring(1, text.lastIndex).split(", ").map { it.toInt() }.toIntArray()
    require(items.contentToString() == text)
    when (key) {
        NR_MODES -> require(text == "[1]" || text == "[2]" || text == "[1, 2]")
        NR_THRESHOLDS -> require(items.size == 4 && items.all { it in -140..-44 } &&
            (1..3).all { items[it] > items[it - 1] })
        else -> error("Unsupported carrier array")
    }
    return items
}

// Both supported writers use exactly the same typed payload. A removed option is
// omitted so the carrier supplies its default. The ownership marker is per SIM.
internal fun Plan.toBundle(token: String): PersistableBundle {
    require(tokenPattern.matches(token))
    return PersistableBundle().apply {
        putString(STAMP, token)
        this@toBundle.values().forEach { (key, value) ->
            when {
                key == NR_MODES || key == NR_THRESHOLDS -> putIntArray(key, parseProfileArray(key, value))
                key == NR_ICONS -> putString(key, value)
                key.endsWith("_int") -> putInt(key, value.toInt())
                key.endsWith("_bool") -> putBoolean(key, value.toBooleanStrict())
                else -> error("Unsupported carrier value")
            }
        }
    }
}
