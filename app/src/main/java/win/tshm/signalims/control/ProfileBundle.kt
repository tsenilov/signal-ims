package win.tshm.signalims.control

import android.os.PersistableBundle

// Both supported writers use exactly the same typed payload. A removed option is
// omitted so the carrier supplies its default. The ownership marker is per SIM.
internal fun Plan.toBundle(token: String): PersistableBundle {
    require(tokenPattern.matches(token))
    return PersistableBundle().apply {
        putString(STAMP, token)
        this@toBundle.values().forEach { (key, value) ->
            when {
                key.endsWith("_int") -> putInt(key, value.toInt())
                key.endsWith("_bool") -> putBoolean(key, value.toBooleanStrict())
                else -> error("Unsupported carrier value")
            }
        }
    }
}
