package com.stavros.graham

// What a Soniox region may look like: one hostname label, within the 63 characters a label may
// have. Anything else could change the host the request is sent to, or make the URL invalid.
private val SONIOX_REGION_PATTERN = Regex("^[a-z0-9-]{1,63}$")

// The range of printable ASCII characters, without the space. The key is sent as an HTTP
// header, where a control character or anything outside ASCII makes the request invalid.
private const val PRINTABLE_ASCII_FIRST = 0x21
private const val PRINTABLE_ASCII_LAST = 0x7E

// The Soniox key and the region it belongs to, which every connection to Soniox is opened with.
class SonioxCredentials(val apiKey: String, val region: String)

/**
 * Reads the Soniox key and region settings and checks that both can be used.
 *
 * @param onInvalid called with a message naming the setting that cannot be used. The key is
 * never written to a log or an error message, so it is only described.
 * @return the credentials, or null when a setting cannot be used.
 */
fun Settings.readSonioxCredentials(onInvalid: (String) -> Unit): SonioxCredentials? {
    val apiKey = sonioxApiKey.trim()
    if (apiKey.isEmpty()) {
        onInvalid("Soniox API key is not set")
        return null
    }
    if (apiKey.any { character -> character.code !in PRINTABLE_ASCII_FIRST..PRINTABLE_ASCII_LAST }) {
        onInvalid("Invalid Soniox API key")
        return null
    }

    val region = sonioxRegion.trim().lowercase()
    if (region.isNotEmpty() && !SONIOX_REGION_PATTERN.matches(region)) {
        onInvalid("Invalid Soniox region")
        return null
    }

    return SonioxCredentials(apiKey, region)
}

/**
 * The regional host of a Soniox service. The default Soniox endpoint serves the "us" region and
 * has no region in its name; every other region gets its own subdomain.
 *
 * @param region the region as [readSonioxCredentials] returns it: trimmed and lowercase.
 * @param service the prefix of the service's hosts, such as `stt-rt` or `tts-rt`.
 */
fun sonioxHost(region: String, service: String): String {
    return if (region.isEmpty() || region == "us") {
        "$service.soniox.com"
    } else {
        "$service.$region.soniox.com"
    }
}
