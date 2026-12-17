package win.tshm.signalims

// Normalize decimal keyboards only at input. ADB still receives exactly six
// ASCII digits and the same port validation applies in ImsController.
internal fun String.asciiDigits(limit: Int): String? {
    if (length > limit) return null
    return buildString(length) {
        for (c in this@asciiDigits) append((c.digitToIntOrNull() ?: return null).digitToChar())
    }
}
