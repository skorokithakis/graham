package com.stavros.graham

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class PhoneToolsTest {
    @Test
    fun ranksPlacesNearestFirstAndFormatsWithRootLocale() {
        val originalLocale = Locale.getDefault()
        try {
            Locale.setDefault(Locale.GERMANY)
            val formatted = formatRankedPlaces(
                places = listOf(
                    RankedPlace("Museum", 38.01, 23.73, 1_234.0f),
                    RankedPlace("Corner Shop", 37.98, 23.72, 80.0f),
                    RankedPlace("Park", 38.0, 23.7, 1_000.0f),
                ),
                accuracyMetres = 12.4f,
            )
            assertEquals(
                "1. Corner Shop: 0.08 km (37.98, 23.72)\n" +
                    "2. Park: 1.00 km (38.0, 23.7)\n" +
                    "3. Museum: 1.23 km (38.01, 23.73)\n" +
                    "Location accuracy: 12 metres.",
                formatted,
            )
        } finally {
            Locale.setDefault(originalLocale)
        }
    }

    @Test
    fun parsePlacesRejectsInvalidListsAndCoordinates() {
        assertInvalid(JSONObject())
        assertInvalid(placesArguments())
        assertInvalid(placesArguments(*Array(51) { place() }))
        assertInvalid(placesArguments(place(name = null)))
        assertInvalid(placesArguments(place(name = "  ")))
        assertInvalid(placesArguments(place(name = "Home\nWork")))
        assertInvalid(placesArguments(place(name = "Home\rWork")))
        assertInvalid(placesArguments(place(latitude = null)))
        assertInvalid(placesArguments(place(latitude = "37.98")))
        assertInvalid(placesArguments(place(latitude = 90.1)))
        assertInvalid(placesArguments(place(latitude = -90.1)))
        assertInvalid(placesArguments(place(longitude = 180.1)))
        assertInvalid(placesArguments(place(longitude = -180.1)))

        val fifty = parsePlaces(placesArguments(*Array(50) { place() }))
        assertEquals(50, (fifty as PlaceListResult.Places).places.size)

        val boundaries = parsePlaces(
            placesArguments(
                place(name = "North", latitude = 90.0, longitude = 180.0),
                place(name = "South", latitude = -90.0, longitude = -180.0),
            ),
        )
        assertEquals(
            listOf(
                Place("North", 90.0, 180.0),
                Place("South", -90.0, -180.0),
            ),
            (boundaries as PlaceListResult.Places).places,
        )
    }

    private fun assertInvalid(arguments: JSONObject) {
        assertTrue(parsePlaces(arguments) is PlaceListResult.Invalid)
    }

    private fun placesArguments(vararg places: JSONObject): JSONObject =
        JSONObject().put("places", JSONArray().apply { places.forEach { put(it) } })

    private fun place(
        name: String? = "Home",
        latitude: Any? = 37.98,
        longitude: Any? = 23.72,
    ): JSONObject = JSONObject().apply {
        if (name != null) put("name", name)
        if (latitude != null) put("latitude", latitude)
        if (longitude != null) put("longitude", longitude)
    }
}
