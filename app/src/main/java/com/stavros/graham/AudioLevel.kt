package com.stavros.graham

/**
 * The loudness of a chunk of microphone samples, mapped the way [WaveformIndicator] draws it: a
 * decibel value shifted so that quiet speech is a few units on the 0-10 scale and loud speech fills
 * it. Both the Symphony recognizer and the Colloquy recorder report it, so the waveform looks the
 * same in both modes.
 *
 * [count] is the number of samples to read from the start of [samples], because a recorder read can
 * return fewer than the buffer holds.
 */
fun audioLevel(samples: ShortArray, count: Int = samples.size): Float {
    if (count <= 0) return 0f
    var sumOfSquares = 0.0
    for (index in 0 until count) {
        val normalised = samples[index] / Short.MAX_VALUE.toDouble()
        sumOfSquares += normalised * normalised
    }
    val linearRms = Math.sqrt(sumOfSquares / count)
    if (linearRms <= 0.0) return 0f
    // 20*log10 of typical speech RMS (~0.05–0.3) gives roughly -26 to -10 dB. Adding 30 maps this
    // to roughly 4–20, then clamping to 0–10.
    val decibels = (20.0 * Math.log10(linearRms)).toFloat() + 30f
    return decibels.coerceAtLeast(0f)
}
