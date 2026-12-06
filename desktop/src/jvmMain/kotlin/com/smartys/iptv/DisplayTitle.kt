package com.smartys.iptv

/** Internationale Anzeige-Bereinigung, exakt wie webOS/Tizen/Enigma2/iOS. */
object DisplayTitle {
    private val bracketPrefix = Regex(
        "^(?:\\[[^\\]]{1,10}\\]|\\([^\\)]{1,10}\\)|\\|[^\\|]{1,10}\\|)\\s*",
        RegexOption.IGNORE_CASE
    )
    private val countryPrefix = Regex("^[A-Za-z]{2,4}\\s*[-:|/•~]\\s*", RegexOption.IGNORE_CASE)
    private val compactCountry = Regex("^[A-Za-z]{2}-(?![A-Za-z]{3,}\\b)", RegexOption.IGNORE_CASE)

    fun clean(raw: String?): String {
        var value = raw?.trim().orEmpty()
        val original = value
        var previous: String
        do {
            previous = value
            value = bracketPrefix.replace(value, "")
            value = countryPrefix.replace(value, "")
            value = compactCountry.replace(value, "")
        } while (value != previous)
        return value.ifEmpty { original }
    }
}
