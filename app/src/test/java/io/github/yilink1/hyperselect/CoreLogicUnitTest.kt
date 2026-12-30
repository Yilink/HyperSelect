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

    @Test
    fun ruleConfigFromJsonToleratesNullAndNonStringElements() {
        val json = """
            {
              "blacklist": ["a/.B", null, 123, "   "],
              "order": ["a/.C", null],
              "blockAiWriting": false,
              "shareBlacklist": [null, "s/.B"],
              "hideMiShare": true,
              "shortcutBlacklist": ["pkg/shortcut.1", false]
            }
        """.trimIndent()
        val parsed = RuleConfig.fromJson(json)
        assertEquals(setOf("a/.B"), parsed.blacklist)
        assertEquals(listOf("a/.C"), parsed.customOrder)
        assertFalse(parsed.blockAiWriting)
        assertEquals(setOf("s/.B"), parsed.shareBlacklist)
        assertTrue(parsed.hideMiShare)
        assertEquals(setOf("pkg/shortcut.1"), parsed.shortcutBlacklist)
    }

    @Test
    fun corruptConfigBackupGuardsTriggerOnlyOnUnparseableExistingData() {
        assertFalse(RuleStore.shouldBackupCorruptConfig(null))
        assertFalse(RuleStore.shouldBackupCorruptConfig(""))
        assertFalse(RuleStore.shouldBackupCorruptConfig("   "))
        assertFalse(RuleStore.shouldBackupCorruptConfig(RuleConfig().toJson()))
        assertTrue(RuleStore.shouldBackupCorruptConfig("{corrupt"))
        assertTrue(RuleStore.shouldBackupCorruptConfig("""{"blacklist":[123],"order":[]}"""))
        assertTrue(RuleStore.shouldBackupCorruptConfig("""{"futureSchema":true}"""))

        assertFalse(TileBackupStore.shouldBackupCorruptBackups(null))
        assertFalse(TileBackupStore.shouldBackupCorruptBackups("  "))
        assertFalse(TileBackupStore.shouldBackupCorruptBackups("[]"))
        assertTrue(TileBackupStore.shouldBackupCorruptBackups("{not-an-array}"))
        assertTrue(TileBackupStore.shouldBackupCorruptBackups("truncated"))
    }

    @Test
    fun bootSessionUsesMonotonicBootCountImmuneToNtpDriftWithTimeFallback() {
        // Same BOOT_COUNT stays active even if wall clock / NTP shifts by hours
        assertTrue(
            RuleStore.isBootSessionActive(
                currentBootCount = 42,
                storedBootCount = 42,
                currentBootTimeMs = 1_700_000_000_000L,
                storedBootTimeMs = 1_700_003_600_000L
            )
        )
        // Incremented BOOT_COUNT (reboot / soft reboot) marks inactive even with identical clock
        assertFalse(
            RuleStore.isBootSessionActive(
                currentBootCount = 43,
                storedBootCount = 42,
                currentBootTimeMs = 1_700_000_000_000L,
                storedBootTimeMs = 1_700_000_000_000L
            )
        )
        // Fallback when BOOT_COUNT is unavailable (-1): 10s tolerance window applies
        assertTrue(
            RuleStore.isBootSessionActive(
                currentBootCount = -1,
                storedBootCount = -1,
                currentBootTimeMs = 1_000_000L,
                storedBootTimeMs = 1_000_000L + RuleStore.BOOT_TIME_TOLERANCE_MS
            )
        )
        assertFalse(
            RuleStore.isBootSessionActive(
                currentBootCount = -1,
                storedBootCount = -1,
                currentBootTimeMs = 1_000_000L,
                storedBootTimeMs = 1_000_000L + RuleStore.BOOT_TIME_TOLERANCE_MS + 1L
            )
        )
        assertFalse(
            RuleStore.isBootSessionActive(
                currentBootCount = -1,
                storedBootCount = -1,
                currentBootTimeMs = 1_000_000L,
                storedBootTimeMs = -1L
            )
        )
    }

    @Test
    fun tileBackupImportRejectsJsonNullFieldsAndEditOnlySnapshots() {
        val nullFieldsJson = """
            {
              "type": "hyperselect_tile_backups",
              "items": [
                {"id": null, "name": null, "timestamp": null, "tiles": null},
                {"id": "", "name": "", "tiles": " , edit , "}
              ]
            }
        """.trimIndent()
        assertNull(TileBackupStore.importFromJson(nullFieldsJson))

        val configWithNullTile = """
            {
              "type": "hyperselect_config",
              "version": 1,
              "config": {"blacklist": [], "order": []},
              "tileBackups": [
                {"id": null, "name": null, "tiles": null},
                {"id": null, "name": null, "tiles": "edit"},
                {"id": null, "name": null, "tiles": "bt,nfc"}
              ]
            }
        """.trimIndent()
        val parsed = requireNotNull(ConfigBackup.importFromJson(configWithNullTile, fallbackSnapshotName = "Unnamed"))
        assertEquals(1, parsed.tileBackups.size)
        assertEquals("Unnamed", parsed.tileBackups[0].name)
        assertTrue(parsed.tileBackups[0].id.isNotBlank() && parsed.tileBackups[0].id != "null")
        assertEquals("bt,nfc", parsed.tileBackups[0].tiles)
    }

    @Test
    fun removedViewTargetsIsolatedAcrossDialogScopesAndTtl() {
        val buffer = RemovedTargetsBuffer<String>(ttlMs = 600_000L)
        val pdfScope = HookPolicy.buildIntentSignature(
            action = "android.intent.action.VIEW",
            mimeType = "application/pdf",
            scheme = "content",
            host = null,
            lastPathSegment = "a.pdf"
        )
        val webScope = HookPolicy.buildIntentSignature(
            action = "android.intent.action.VIEW",
            mimeType = null,
            scheme = "https",
            host = "github.com",
            lastPathSegment = "repo"
        )
        val otherHostWebScope = HookPolicy.buildIntentSignature(
            action = "android.intent.action.VIEW",
            mimeType = null,
            scheme = "https",
            host = "b23.tv",
            lastPathSegment = "abc"
        )
        val sendScope = HookPolicy.buildIntentSignature(
            action = "android.intent.action.SEND",
            mimeType = "text/plain",
            scheme = null,
            host = null
        )

        // Same dialog multi-pass (sort -> processSortedList -> MiuiChooserGrid) keeps targets
        buffer.syncScope(pdfScope)
        buffer.record(listOf("com.wps/.PdfViewer"), nowMs = 1_000L, scope = pdfScope)
        buffer.syncScope(pdfScope)
        buffer.record(emptyList(), nowMs = 1_050L, scope = null)
        assertEquals(listOf("com.wps/.PdfViewer"), buffer.take(nowMs = 2_000L))
        assertTrue("take() must consume stored targets", buffer.take(nowMs = 2_001L).isEmpty())

        // Cross-dialog switch (PDF dismissed -> HTTPS "Always") must clear stale PDF target
        buffer.syncScope(pdfScope)
        buffer.record(listOf("com.wps/.PdfViewer"), nowMs = 3_000L, scope = pdfScope)
        buffer.syncScope(webScope)
        assertTrue(buffer.take(nowMs = 4_000L).isEmpty())

        // Different HTTPS host clears stale targets from previous host
        buffer.syncScope(webScope)
        buffer.record(listOf("com.browser/.A"), nowMs = 5_000L, scope = webScope)
        buffer.syncScope(otherHostWebScope)
        assertTrue(buffer.take(nowMs = 5_100L).isEmpty())

        // VIEW -> SEND clears stale targets
        buffer.syncScope(webScope)
        buffer.record(listOf("com.browser/.A"), nowMs = 6_000L, scope = webScope)
        buffer.syncScope(sendScope)
        assertTrue(buffer.take(nowMs = 6_100L).isEmpty())

        // TTL expiration drops stale targets
        buffer.syncScope(webScope)
        buffer.record(listOf("com.browser/.A"), nowMs = 10_000L, scope = webScope)
        assertTrue(buffer.take(nowMs = 10_000L + 600_001L).isEmpty())
    }
}
