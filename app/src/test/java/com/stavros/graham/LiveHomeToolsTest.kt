package com.stavros.graham

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveHomeToolsTest {
    private fun availableHomeTools(catalogueText: String, homeCommandUrl: String): LiveHomeTools {
        val result = loadLiveHomeTools(catalogueText, homeCommandUrl)
        assertTrue("expected available tools, got $result", result is LiveHomeToolsResult.Available)
        return (result as LiveHomeToolsResult.Available).homeTools
    }

    private fun enumValues(property: JSONObject): List<String> {
        val values = property.getJSONArray("enum")
        return (0 until values.length()).map { index -> values.getString(index) }
    }

    @Test
    fun buildsDeclarationsFromTheFullCatalogue() {
        val declarations = availableHomeTools(SAMPLE_CATALOGUE, "https://gweet.example/hook?key=secret")
            .declarations
            .associateBy { declaration -> declaration.name }

        assertEquals(
            setOf(
                "set_lights",
                "set_light_brightness",
                "set_light_color",
                "set_device",
                "set_automation",
                "wake_computer",
                "open_building_door",
            ),
            declarations.keys,
        )
        assertFalse(declarations.containsKey("goodnight"))

        val lights = declarations.getValue("set_lights")
        assertTrue(lights.description.contains("small lamp"))
        assertTrue(lights.description.contains("ceiling light"))
        val lightProperties = lights.parameters.getJSONObject("properties")
        assertEquals(
            listOf(
                "living room",
                "middle bathroom",
                "kitchen",
                "bedroom",
                "office",
                "hallway",
                "all",
                "living room ceiling",
            ),
            enumValues(lightProperties.getJSONObject("room")),
        )
        assertEquals(listOf("on", "off"), enumValues(lightProperties.getJSONObject("state")))

        val brightnessProperties = declarations.getValue("set_light_brightness")
            .parameters
            .getJSONObject("properties")
        assertEquals(
            listOf("middle bathroom", "kitchen", "bedroom", "office", "hallway", "living room ceiling"),
            enumValues(brightnessProperties.getJSONObject("room")),
        )
        val percent = brightnessProperties.getJSONObject("percent")
        assertEquals("integer", percent.getString("type"))
        assertEquals(0, percent.getInt("minimum"))
        assertEquals(100, percent.getInt("maximum"))

        val colorProperties = declarations.getValue("set_light_color")
            .parameters
            .getJSONObject("properties")
        assertEquals(
            listOf("middle bathroom", "kitchen", "bedroom", "office", "hallway", "living room ceiling"),
            enumValues(colorProperties.getJSONObject("room")),
        )
        assertEquals("string", colorProperties.getJSONObject("color").getString("type"))

        val deviceActions = enumValues(
            declarations.getValue("set_device")
                .parameters
                .getJSONObject("properties")
                .getJSONObject("action"),
        )
        assertEquals(
            listOf(
                "christmas tree on",
                "christmas tree off",
                "tv on",
                "tv off",
                "printer on",
                "vacuum start",
                "vacuum dock",
            ),
            deviceActions,
        )
        assertFalse(deviceActions.contains("printer off"))

        val automation = declarations.getValue("set_automation")
        assertTrue(automation.description.contains("middle bathroom"))
        val automationProperties = automation.parameters.getJSONObject("properties")
        assertEquals(
            listOf("living room", "middle bathroom", "bedroom", "office", "hallway", "all"),
            enumValues(automationProperties.getJSONObject("room")),
        )
        assertEquals(listOf("on", "off"), enumValues(automationProperties.getJSONObject("state")))

        assertEquals("Wake the computer.", declarations.getValue("wake_computer").description)
        assertEquals("Open the building door.", declarations.getValue("open_building_door").description)
    }

    @Test
    fun offersOnlyToolsWhoseFormsArePresent() {
        val declarations = availableHomeTools(
            """
            {
              "commands": [
                {
                  "command": "tv on|off",
                  "target": "tv",
                  "targets": ["tv"],
                  "actions": ["on", "off"],
                  "values": {}
                }
              ]
            }
            """,
            "https://gweet.example/hook",
        ).declarations

        assertEquals(listOf("set_device", "open_building_door"), declarations.map { declaration -> declaration.name })
        val actionProperty = declarations.first()
            .parameters
            .getJSONObject("properties")
            .getJSONObject("action")
        assertEquals(listOf("tv on", "tv off"), enumValues(actionProperty))
    }

    @Test
    fun catalogueWithOnlyLivingRoomBrightnessOffersNoToolsIncludingTheDoor() {
        val result = loadLiveHomeTools(
            """
            {
              "commands": [
                {
                  "command": "<room> light brightness 0..100",
                  "target": "room lights",
                  "targets": ["living room"],
                  "actions": ["brightness"],
                  "values": {
                    "room": ["living room"],
                    "brightness": {"minimum": 0, "maximum": 100}
                  }
                }
              ]
            }
            """,
            "https://gweet.example/hook",
        )
        assertEquals(
            LiveHomeToolsResult.Disabled("catalogue has no usable commands"),
            result,
        )
    }

    @Test
    fun disabledPathReportsOnlyTheReasonWithoutTheUrlOrCatalogue() {
        val secretUrl = "https://gweet.example/hook?key=supersecret"

        assertEquals(
            LiveHomeToolsResult.Disabled("home command URL is not set"),
            loadLiveHomeTools(SAMPLE_CATALOGUE, "   "),
        )
        assertEquals(
            LiveHomeToolsResult.Disabled("home command catalogue is not set"),
            loadLiveHomeTools("  \n", secretUrl),
        )

        val malformed = loadLiveHomeTools("{not json", secretUrl)
        assertTrue(malformed is LiveHomeToolsResult.Disabled)
        val reason = (malformed as LiveHomeToolsResult.Disabled).reason
        assertTrue(reason.isNotBlank())
        assertFalse(reason.contains(secretUrl))
        assertFalse(reason.contains("not json"))
    }
}
