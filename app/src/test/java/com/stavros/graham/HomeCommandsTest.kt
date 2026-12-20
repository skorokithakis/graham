package com.stavros.graham

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

internal const val SAMPLE_CATALOGUE = """
{
  "commands": [
    {
      "command": "<room> light on|off",
      "target": "room lights",
      "targets": ["living room", "middle bathroom", "kitchen", "bedroom", "office", "hallway"],
      "actions": ["on", "off"],
      "values": {
        "room": ["living room", "middle bathroom", "kitchen", "bedroom", "office", "hallway"],
        "state": ["on", "off"]
      }
    },
    {
      "command": "<room> light brightness 0..100",
      "target": "room lights",
      "targets": ["middle bathroom", "kitchen", "bedroom", "office", "hallway"],
      "actions": ["brightness"],
      "values": {
        "room": ["middle bathroom", "kitchen", "bedroom", "office", "hallway"],
        "brightness": {"minimum": 0, "maximum": 100}
      }
    },
    {
      "command": "<room> light color RRGGBB",
      "target": "room lights",
      "targets": ["middle bathroom", "kitchen", "bedroom", "office", "hallway"],
      "actions": ["color"],
      "values": {
        "room": ["middle bathroom", "kitchen", "bedroom", "office", "hallway"],
        "color": "RRGGBB"
      }
    },
    {
      "command": "living room ceiling on|off",
      "target": "living room ceiling",
      "targets": ["living room ceiling"],
      "actions": ["on", "off"],
      "values": {"state": ["on", "off"]}
    },
    {
      "command": "living room ceiling brightness 0..100",
      "target": "living room ceiling",
      "targets": ["living room ceiling"],
      "actions": ["brightness"],
      "values": {"brightness": {"minimum": 0, "maximum": 100}}
    },
    {
      "command": "living room ceiling color RRGGBB",
      "target": "living room ceiling",
      "targets": ["living room ceiling"],
      "actions": ["color"],
      "values": {"color": "RRGGBB"}
    },
    {
      "command": "all lights on|off",
      "target": "all room lights",
      "targets": ["all"],
      "actions": ["on", "off"],
      "values": {"state": ["on", "off"]}
    },
    {
      "command": "christmas tree on|off",
      "target": "christmas tree",
      "targets": ["christmas tree"],
      "actions": ["on", "off"],
      "values": {}
    },
    {
      "command": "tv on|off",
      "target": "tv",
      "targets": ["tv"],
      "actions": ["on", "off"],
      "values": {}
    },
    {
      "command": "printer on|off",
      "target": "printer",
      "targets": ["printer"],
      "actions": ["on", "off"],
      "values": {}
    },
    {
      "command": "vacuum start|dock",
      "target": "vacuum",
      "targets": ["vacuum"],
      "actions": ["start", "dock"],
      "values": {"action": ["start", "dock"]}
    },
    {
      "command": "computer wake",
      "target": "computer",
      "targets": ["computer"],
      "actions": ["wake"],
      "values": {}
    },
    {
      "command": "automation on|off",
      "target": "automation",
      "targets": ["living room", "bedroom", "office", "hallway"],
      "actions": ["on", "off"],
      "values": {"state": ["on", "off"]}
    },
    {
      "command": "<room> automation on|off",
      "target": "room automation",
      "targets": ["living room", "middle bathroom", "bedroom", "office", "hallway"],
      "actions": ["on", "off"],
      "values": {
        "room": ["living room", "middle bathroom", "bedroom", "office", "hallway"],
        "state": ["on", "off"]
      }
    },
    {
      "command": "goodnight",
      "target": "house",
      "targets": ["house"],
      "actions": ["goodnight"],
      "values": {}
    },
    {
      "command": "bedroom projector on|off",
      "target": "bedroom projector",
      "targets": ["bedroom projector"],
      "actions": ["on", "off"],
      "values": {}
    },
    {
      "command": "future ac on|off",
      "target": "future ac",
      "targets": ["future ac"],
      "actions": ["on", "off"],
      "values": {}
    }
  ]
}
"""

class HomeCommandsTest {
    private fun parsedCatalogue(text: String = SAMPLE_CATALOGUE): HomeCommandCatalogue {
        val result = parseHomeCommandCatalogue(text)
        assertTrue("expected a parsed catalogue, got $result", result is HomeCommandCatalogueParseResult.Parsed)
        return (result as HomeCommandCatalogueParseResult.Parsed).catalogue
    }

    private fun accepted(result: HomeCommandResult): String {
        assertTrue("expected accepted, got $result", result is HomeCommandResult.Accepted)
        return (result as HomeCommandResult.Accepted).command
    }

    private fun assertRefused(result: HomeCommandResult) {
        assertTrue("expected refused, got $result", result is HomeCommandResult.Refused)
    }

    private fun arguments(vararg pairs: Pair<String, Any?>): JSONObject =
        JSONObject().apply { pairs.forEach { (name, value) -> put(name, value) } }

    @Test
    fun parsesTheFullCatalogueAndBuildsCommands() {
        val catalogue = parsedCatalogue()

        assertEquals(14, catalogue.recognisedFormCount)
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
            catalogue.lightPowerRooms,
        )
        assertEquals(listOf("on", "off"), catalogue.lightPowerStates)
        assertEquals(
            listOf("middle bathroom", "kitchen", "bedroom", "office", "hallway", "living room ceiling"),
            catalogue.lightBrightnessRooms,
        )
        assertEquals(0, catalogue.lightBrightnessMinimum)
        assertEquals(100, catalogue.lightBrightnessMaximum)
        assertEquals(catalogue.lightBrightnessRooms, catalogue.lightColorRooms)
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
            catalogue.deviceActions,
        )
        assertEquals(
            listOf("living room", "middle bathroom", "bedroom", "office", "hallway", "all"),
            catalogue.automationRooms,
        )
        assertEquals(listOf("on", "off"), catalogue.automationStates)
        assertTrue(catalogue.hasComputerWake)

        assertEquals(
            "kitchen light on",
            accepted(catalogue.buildCommand("set_lights", arguments("room" to "kitchen", "state" to "on"))),
        )
        assertEquals(
            "living room light off",
            accepted(catalogue.buildCommand("set_lights", arguments("room" to "living room", "state" to "off"))),
        )
        assertEquals(
            "all lights off",
            accepted(catalogue.buildCommand("set_lights", arguments("room" to "all", "state" to "off"))),
        )
        assertEquals(
            "living room ceiling on",
            accepted(
                catalogue.buildCommand(
                    "set_lights",
                    arguments("room" to "living room ceiling", "state" to "on"),
                ),
            ),
        )
        assertEquals(
            "kitchen light brightness 50",
            accepted(
                catalogue.buildCommand(
                    "set_light_brightness",
                    arguments("room" to "kitchen", "percent" to 50),
                ),
            ),
        )
        assertEquals(
            "living room ceiling brightness 0",
            accepted(
                catalogue.buildCommand(
                    "set_light_brightness",
                    arguments("room" to "living room ceiling", "percent" to 0),
                ),
            ),
        )
        assertEquals(
            "kitchen light brightness 50",
            accepted(
                catalogue.buildCommand(
                    "set_light_brightness",
                    arguments("room" to "kitchen", "percent" to 50.0),
                ),
            ),
        )
        assertEquals(
            "kitchen light color ff00aa",
            accepted(
                catalogue.buildCommand(
                    "set_light_color",
                    arguments("room" to "kitchen", "color" to "FF00aa"),
                ),
            ),
        )
        assertEquals(
            "living room ceiling color 0000ff",
            accepted(
                catalogue.buildCommand(
                    "set_light_color",
                    arguments("room" to "living room ceiling", "color" to "0000FF"),
                ),
            ),
        )
        assertEquals(
            "tv off",
            accepted(catalogue.buildCommand("set_device", arguments("action" to "tv off"))),
        )
        assertEquals(
            "printer on",
            accepted(catalogue.buildCommand("set_device", arguments("action" to "printer on"))),
        )
        assertEquals(
            "automation off",
            accepted(catalogue.buildCommand("set_automation", arguments("room" to "all", "state" to "off"))),
        )
        assertEquals(
            "bedroom automation on",
            accepted(
                catalogue.buildCommand("set_automation", arguments("room" to "bedroom", "state" to "on")),
            ),
        )
        assertEquals("computer wake", accepted(catalogue.buildCommand("wake_computer", JSONObject())))
        assertEquals(
            "building door open",
            accepted(catalogue.buildCommand("open_building_door", JSONObject())),
        )
    }

    @Test
    fun refusesCommandsOutsideTheRecognisedFormsAndValues() {
        val catalogue = parsedCatalogue()

        assertFalse(catalogue.deviceActions.contains("printer off"))
        assertRefused(catalogue.buildCommand("set_device", arguments("action" to "printer off")))
        assertRefused(catalogue.buildCommand("goodnight", JSONObject()))
        assertRefused(catalogue.buildCommand("set_device", arguments("action" to "bedroom projector on")))
        assertRefused(catalogue.buildCommand("set_device", arguments("action" to "vacuum off")))
        assertRefused(catalogue.buildCommand("set_device", arguments("action" to "tv")))

        assertRefused(
            catalogue.buildCommand("set_light_brightness", arguments("room" to "kitchen", "percent" to 101)),
        )
        assertRefused(
            catalogue.buildCommand("set_light_brightness", arguments("room" to "living room ceiling", "percent" to -1)),
        )
        assertRefused(
            catalogue.buildCommand("set_light_brightness", arguments("room" to "living room", "percent" to 50)),
        )
        assertRefused(
            catalogue.buildCommand("set_light_brightness", arguments("room" to "kitchen", "percent" to 50.5)),
        )
        assertRefused(
            catalogue.buildCommand("set_light_brightness", arguments("room" to "kitchen", "percent" to "50")),
        )
        assertRefused(
            catalogue.buildCommand("set_light_brightness", arguments("room" to "kitchen")),
        )

        assertRefused(
            catalogue.buildCommand("set_light_color", arguments("room" to "kitchen", "color" to "FFF")),
        )
        assertRefused(
            catalogue.buildCommand("set_light_color", arguments("room" to "kitchen", "color" to "GGGGGG")),
        )
        assertRefused(
            catalogue.buildCommand("set_light_color", arguments("room" to "living room", "color" to "ff0000")),
        )

        assertRefused(catalogue.buildCommand("set_lights", arguments("room" to "garage", "state" to "on")))
        assertRefused(catalogue.buildCommand("set_lights", arguments("room" to "kitchen", "state" to "dim")))
        assertRefused(catalogue.buildCommand("set_automation", arguments("room" to "kitchen", "state" to "on")))
        assertRefused(catalogue.buildCommand("set_automation", arguments("room" to "all", "state" to "toggle")))
    }

    @Test
    fun supportsAPartialCatalogueWithAbsentFormsAndRoomsLeftOut() {
        val onlyTelevision = parsedCatalogue(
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
        )

        assertEquals(1, onlyTelevision.recognisedFormCount)
        assertEquals(listOf("tv on", "tv off"), onlyTelevision.deviceActions)
        assertTrue(onlyTelevision.lightPowerRooms.isEmpty())
        assertTrue(onlyTelevision.lightPowerStates.isEmpty())
        assertTrue(onlyTelevision.lightBrightnessRooms.isEmpty())
        assertNull(onlyTelevision.lightBrightnessMinimum)
        assertNull(onlyTelevision.lightBrightnessMaximum)
        assertTrue(onlyTelevision.lightColorRooms.isEmpty())
        assertTrue(onlyTelevision.automationRooms.isEmpty())
        assertTrue(onlyTelevision.automationStates.isEmpty())
        assertFalse(onlyTelevision.hasComputerWake)

        assertEquals(
            "tv on",
            accepted(onlyTelevision.buildCommand("set_device", arguments("action" to "tv on"))),
        )
        assertRefused(
            onlyTelevision.buildCommand("set_lights", arguments("room" to "kitchen", "state" to "on")),
        )
        assertRefused(onlyTelevision.buildCommand("wake_computer", JSONObject()))
        // The building door is the one command outside the catalogue, and it is only reachable from
        // a catalogue that parsed, which this one did.
        assertEquals(
            "building door open",
            accepted(onlyTelevision.buildCommand("open_building_door", JSONObject())),
        )

        val kitchenOnly = parsedCatalogue(
            """
            {
              "commands": [
                {
                  "command": "<room> light on|off",
                  "target": "room lights",
                  "targets": ["kitchen"],
                  "actions": ["on", "off"],
                  "values": {"room": ["kitchen"], "state": ["on", "off"]}
                }
              ]
            }
            """,
        )
        assertEquals(listOf("kitchen"), kitchenOnly.lightPowerRooms)
        assertEquals(
            "kitchen light on",
            accepted(kitchenOnly.buildCommand("set_lights", arguments("room" to "kitchen", "state" to "on"))),
        )
        assertRefused(
            kitchenOnly.buildCommand("set_lights", arguments("room" to "living room", "state" to "on")),
        )

        val ceilingBrightnessOnly = parsedCatalogue(
            """
            {
              "commands": [
                {
                  "command": "living room ceiling brightness 0..100",
                  "target": "living room ceiling",
                  "targets": ["living room ceiling"],
                  "actions": ["brightness"],
                  "values": {"brightness": {"minimum": 0, "maximum": 100}}
                }
              ]
            }
            """,
        )
        assertEquals(listOf("living room ceiling"), ceilingBrightnessOnly.lightBrightnessRooms)
        assertEquals(0, ceilingBrightnessOnly.lightBrightnessMinimum)
        assertEquals(100, ceilingBrightnessOnly.lightBrightnessMaximum)
        assertTrue(ceilingBrightnessOnly.lightColorRooms.isEmpty())
        assertEquals(
            "living room ceiling brightness 75",
            accepted(
                ceilingBrightnessOnly.buildCommand(
                    "set_light_brightness",
                    arguments("room" to "living room ceiling", "percent" to 75),
                ),
            ),
        )
        assertRefused(
            ceilingBrightnessOnly.buildCommand(
                "set_light_brightness",
                arguments("room" to "kitchen", "percent" to 75),
            ),
        )
    }

    @Test
    fun ignoresUnknownAndGoodnightForms() {
        val unknownOnly = parseHomeCommandCatalogue(
            """{"commands":[{"command":"exit everything","target":"house","targets":["house"],"actions":["exit"],"values":{}}]}""",
        )
        assertTrue(unknownOnly is HomeCommandCatalogueParseResult.Invalid)

        val goodnightOnly = parseHomeCommandCatalogue(
            """{"commands":[{"command":"goodnight","target":"house","targets":["house"],"actions":["goodnight"],"values":{}}]}""",
        )
        assertTrue(goodnightOnly is HomeCommandCatalogueParseResult.Invalid)

        val catalogue = parsedCatalogue()
        assertEquals(14, catalogue.recognisedFormCount)
    }

    @Test
    fun ignoresUnknownFormsWithDifferentValueShapes() {
        val catalogue = parsedCatalogue(
            """
            {
              "commands": [
                {
                  "command": "future ac on|off",
                  "target": "future ac",
                  "targets": "not-a-list",
                  "actions": {"on": true},
                  "values": "not-an-object"
                },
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
        )
        assertEquals(1, catalogue.recognisedFormCount)
        assertEquals(listOf("tv on", "tv off"), catalogue.deviceActions)
    }

    @Test
    fun neverOffersLivingRoomForBrightnessOrColour() {
        val catalogue = parsedCatalogue(
            """
            {
              "commands": [
                {
                  "command": "<room> light brightness 0..100",
                  "target": "room lights",
                  "targets": ["living room", "kitchen"],
                  "actions": ["brightness"],
                  "values": {
                    "room": ["living room", "kitchen"],
                    "brightness": {"minimum": 0, "maximum": 100}
                  }
                },
                {
                  "command": "<room> light color RRGGBB",
                  "target": "room lights",
                  "targets": ["living room", "kitchen"],
                  "actions": ["color"],
                  "values": {"room": ["living room", "kitchen"], "color": "RRGGBB"}
                }
              ]
            }
            """,
        )
        assertEquals(listOf("kitchen"), catalogue.lightBrightnessRooms)
        assertEquals(listOf("kitchen"), catalogue.lightColorRooms)
        assertRefused(
            catalogue.buildCommand("set_light_brightness", arguments("room" to "living room", "percent" to 50)),
        )
        assertRefused(
            catalogue.buildCommand("set_light_color", arguments("room" to "living room", "color" to "ff0000")),
        )
    }

    @Test
    fun rejectsCatalogueWhoseOnlyRoomsAreLivingRoomBrightnessOrColour() {
        val result = parseHomeCommandCatalogue(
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
                },
                {
                  "command": "<room> light color RRGGBB",
                  "target": "room lights",
                  "targets": ["living room"],
                  "actions": ["color"],
                  "values": {"room": ["living room"], "color": "RRGGBB"}
                }
              ]
            }
            """,
        )
        assertTrue(result is HomeCommandCatalogueParseResult.Invalid)
        assertEquals(
            "catalogue has no usable commands",
            (result as HomeCommandCatalogueParseResult.Invalid).reason,
        )
    }

    @Test
    fun reportsBlankAsBlankAndRejectsMalformedOrInconsistentCatalogues() {
        assertTrue(
            parseHomeCommandCatalogue("   \n") is HomeCommandCatalogueParseResult.Blank,
        )

        val invalidPayloads = listOf(
            """{""",
            """{}""",
            """{"commands":[]}""",
            """{"commands":[{"command":"tv on|off","target":"tv","targets":["tv"],"values":{}}]}""",
            """{"commands":[{"command":"tv on|off","target":"tv","targets":["tv"],"actions":["on","off"]}]}""",
            """{"commands":[{"command":"<room> light on|off","target":"room lights","targets":["kitchen"],"actions":["on","off"],"values":{"state":["on","off"]}}]}""",
            """{"commands":[{"command":"automation on|off","target":"automation","targets":["bedroom"],"actions":["on","off"],"values":{"room":["bedroom"],"state":["on","off"]}}]}""",
            """{"commands":[{"command":"<room> light brightness 0..100","target":"room lights","targets":["kitchen"],"actions":["brightness"],"values":{"room":["kitchen"],"brightness":{"minimum":0,"maximum":200}}}]}""",
            """{"commands":[{"command":"<room> light color RRGGBB","target":"room lights","targets":["kitchen"],"actions":["color"],"values":{"room":"kitchen","color":"RRGGBB"}}]}""",
            """{"commands":[{"command":"tv on|off","target":"tv","targets":null,"actions":["on","off"],"values":{}}]}""",
            """{"commands":[{"command":"<room> light on|off","target":"room lights","targets":["kitchen"],"actions":["on"],"values":{"room":["kitchen"],"state":["on"]}}]}""",
            """{"commands":[{"command":"<room> light on|off","target":"room lights","targets":["kitchen"],"actions":["on","off"],"values":{"room":["kitchen"],"state":["on"]}}]}""",
            """{"commands":[{"command":"vacuum start|dock","target":"vacuum","targets":["vacuum"],"actions":["start"],"values":{"action":["start"]}}]}""",
            """{"commands":[{"command":"printer on|off","target":"printer","targets":["printer"],"actions":["on"],"values":{}}]}""",
            """{"commands":[{"command":"<room> light brightness 0..100","target":"room lights","targets":["kitchen"],"actions":["brightness"],"values":{"room":["bedroom"],"brightness":{"minimum":0,"maximum":100}}}]}""",
            """{"commands":[{"command":"<room> light brightness 0..100","target":"room lights","targets":["kitchen"],"actions":["brightness"],"values":{"room":[],"brightness":{"minimum":0,"maximum":100}}}]}""",
            """{"commands":[{"command":"<room> light color RRGGBB","target":"room lights","targets":["kitchen"],"actions":["color"],"values":{"room":["bedroom"],"color":"RRGGBB"}}]}""",
            """{"commands":[{"command":"tv on|off","target":"tv","targets":["tv"],"actions":["on","off"],"values":{"state":["on","off"]}}]}""",
            """{"commands":[{"command":"tv on|off","target":"tv","targets":["tv"],"actions":["on","off"],"values":{}}]} trailing""",
        )
        for (payload in invalidPayloads) {
            val result = parseHomeCommandCatalogue(payload)
            assertTrue("expected invalid for $payload, got $result", result is HomeCommandCatalogueParseResult.Invalid)
            val reason = (result as HomeCommandCatalogueParseResult.Invalid).reason
            assertTrue("expected a reason for $payload", reason.isNotBlank())
            assertFalse("reason echoed the JSON for $payload", reason.contains(payload))
        }
    }
}
