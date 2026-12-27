package io.github.yilink1.hyperselect

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CoreLogicUnitTest {

    @Test
    fun ruleConfigRoundTripAndValidation() {
        val original = RuleConfig(
            blacklist = setOf("a/.B", "c/.D"),
            customOrder = listOf("a/.C", "e/.F"),
            blockAiWriting = false,
            debugLogging = true,
            shareBlacklist = setOf("s/.B"),
            shareCustomOrder = listOf("s/.P1", "s/.P2"),
            openWithBlacklist = setOf("o/.B"),
            openWithCustomOrder = listOf("o/.P"),
            tileBlacklist = setOf("t/.B"),
            hideMiShare = true,
            hideDirectShare = true,
            shortcutBlacklist = setOf("pkg/shortcut.id")
        )
        val json = original.toJson()
        assertEquals(original, RuleConfig.parseResponse(json))
        assertEquals(original, RuleConfig.fromJson(json))

        // Invalid / truncated payloads must fail strict parseResponse instead of resetting to empty
        listOf(
            null,
            "",
            "   ",
            "{",
            "{}",
            "null",
            """{"blacklist":[],"order":[1]}""",
            """{"blacklist":null,"order":[]}"""
        ).forEach { invalid ->
            assertNull("Expected null for invalid response: $invalid", RuleConfig.parseResponse(invalid))
        }

        // Backward compatibility: older JSON lacking newer optional fields parses cleanly
        val legacyJson = """{"blacklist":["a/.B","  "],"order":["a/.C"]}"""
        val parsedLegacy = requireNotNull(RuleConfig.parseResponse(legacyJson))
        assertEquals(setOf("a/.B"), parsedLegacy.blacklist)
        assertEquals(listOf("a/.C"), parsedLegacy.customOrder)
        assertTrue(parsedLegacy.blockAiWriting)
        assertFalse(parsedLegacy.debugLogging)
        assertFalse(parsedLegacy.hideMiShare)
        assertFalse(parsedLegacy.hideDirectShare)
        assertTrue(parsedLegacy.shortcutBlacklist.isEmpty())

        // fromJson degrades safely to default config on corrupt input
        assertEquals(RuleConfig(), RuleConfig.fromJson(null))
        assertEquals(RuleConfig(), RuleConfig.fromJson("not-json"))
    }

    @Test
    fun configBackupRoundTripAndFiltering() {
        val original = RuleConfig(
            blacklist = setOf("a/.B"),
            customOrder = listOf("a/.C"),
            blockAiWriting = false,
            debugLogging = true,
            shareBlacklist = setOf("s/.B"),
            shareCustomOrder = listOf("s/.P"),
            openWithBlacklist = setOf("o/.B"),
            openWithCustomOrder = listOf("o/.P"),
            tileBlacklist = setOf("t/.B"),
            hideMiShare = true,
            hideDirectShare = true,
            shortcutBlacklist = setOf("pkg/shortcut.id")
        )
        val snapshots = listOf(
            TileBackupItem(id = "1", name = "Default", timestamp = 1234L, tiles = "wifi,bt"),
            TileBackupItem(id = "2", name = "", timestamp = 5678L, tiles = "bt,flashlight")
        )

        val exported = ConfigBackup.exportToJson(original, snapshots)
        assertFalse("debugLogging must not be exported", exported.contains("debugLogging"))

        val imported = requireNotNull(ConfigBackup.importFromJson(exported, fallbackSnapshotName = "Unnamed"))
        assertEquals(original.copy(debugLogging = false), imported.config)
        assertEquals(2, imported.tileBackups.size)
        assertEquals("Default", imported.tileBackups[0].name)
        assertEquals("Unnamed", imported.tileBackups[1].name)

        // Reject wrong backup type or missing/invalid config
        assertNull(ConfigBackup.importFromJson("{}"))
        assertNull(ConfigBackup.importFromJson(TileBackupStore.exportToJson(snapshots)))
        assertNull(ConfigBackup.importFromJson("""{"type":"hyperselect_config","config":{}}"""))
        assertNull(ConfigBackup.importFromJson("[]"))

        // Blank-tiles snapshots inside tileBackups are skipped
        val withEmptyTile = """
            {
              "type": "hyperselect_config",
              "version": 1,
              "config": {"blacklist": [], "order": []},
              "tileBackups": [
                {"name": "Empty", "tiles": "   "},
                {"name": "Valid", "tiles": "bt,nfc"}
              ]
            }
        """.trimIndent()
        val filtered = requireNotNull(ConfigBackup.importFromJson(withEmptyTile))
        assertEquals(1, filtered.tileBackups.size)
        assertEquals("Valid", filtered.tileBackups[0].name)
    }

    @Test
    fun tileBackupImportRejectsInvalidAndEmptyTilesPayloads() {
        val snapshots = listOf(
            TileBackupItem(id = "1", name = "Main", timestamp = 1000L, tiles = "wifi,bt,custom(a/.Tile)")
        )
        val exported = TileBackupStore.exportToJson(snapshots)
        val parsed = requireNotNull(TileBackupStore.importFromJson(exported))
        assertEquals(1, parsed.size)
        assertEquals("Main", parsed[0].name)
        assertEquals("wifi,bt,custom(a/.Tile)", parsed[0].tiles)

        // Legacy raw array format still supported
        val rawArray = """[{"name":"Raw","tiles":"bt,nfc"},{"name":"Bad","tiles":""},"not-an-object"]"""
        val parsedRaw = requireNotNull(TileBackupStore.importFromJson(rawArray))
        assertEquals(1, parsedRaw.size)
        assertEquals("Raw", parsedRaw[0].name)

        // Unrelated JSON arrays without tiles must be treated as invalid (null), not valid empty items
        assertNull(TileBackupStore.importFromJson("""[{"a":1},{"name":"no-tiles"}]"""))
        assertNull(TileBackupStore.importFromJson("""{"type":"hyperselect_tile_backups","items":[{"name":"empty","tiles":"  "}]}"""))
        assertNull(TileBackupStore.importFromJson("""{"type":"hyperselect_config","config":{"blacklist":[],"order":[]}}"""))
        assertNull(TileBackupStore.importFromJson("invalid"))
        assertNull(TileBackupStore.importFromJson("[]"))
    }

    @Test
    fun tileSettingsHasTilesIgnoresEditAndBlanks() {
        assertFalse(TileSettings.hasTiles(""))
        assertFalse(TileSettings.hasTiles(" , , "))
        assertFalse(TileSettings.hasTiles("edit"))
        assertFalse(TileSettings.hasTiles(" , edit , "))
        assertTrue(TileSettings.hasTiles("wifi"))
        assertTrue(TileSettings.hasTiles("custom(com.example/.MyTile),edit"))
    }

    @Test
    fun tileVisualsSplitSpecsFiltersSystemFixedTiles() {
        val specs = TileVisuals.splitSpecs(" wifi , cell, bt , vowifi1, custom(com.example/.Tile), vowifi2, , edit ")
        assertEquals(listOf("bt", "custom(com.example/.Tile)"), specs)
        assertNotNull(TileVisuals.splitSpecs(""))
        assertTrue(TileVisuals.splitSpecs("wifi,cell,edit").isEmpty())
    }
}
