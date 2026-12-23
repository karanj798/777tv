package xyz.billybishop4.fleet.tv

import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * StbEmu backup import: parser, ZIP extraction, and preview/apply
 * classification. Fixtures are synthetic, in the 1.1.9 shape read
 * from StbEmu's backup writer code (metadata + profiles array, Gson
 * field names, nulls omitted) — invented hosts, MACs, serials and
 * device IDs only.
 */
class StbEmuImportTest {
    private var nextId = 0
    private fun ids(): () -> String = { "imported-${nextId++}" }

    private fun backup(vararg profiles: String): String =
        """{"metadata":{"app_flavor":"googleplay_pro","app_version":10110900},"profiles":[${profiles.joinToString(",")}]}"""

    private fun profile(
        name: String = "Home",
        url: String = "http://portal.example/stalker_portal/c/",
        mac: String = "00:1A:79:00:00:01",
        extra: String = "",
    ): String =
        """{"uuid":"00000000-0000-0000-0000-000000000001","name":"$name","stb_model":"mag-254","portal_url":"$url","mac_address":"$mac","serial_number":"SYNTHSERIAL01","device_id":"AAAA1111BBBB2222","send_device_id":true,"hardware_version":"2.20-IB-00","image_version":"218"$extra}"""

    private fun zipOf(vararg entries: Pair<String, String>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            for ((name, content) in entries) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(content.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
        }
        return out.toByteArray()
    }

    @Test fun `parses a 1_1_9 profiles payload with identity fields`() {
        val parse = parseStbEmuBackup(backup(profile()))
        assertNull(parse.fatal)
        assertEquals(1, parse.drafts.size)
        val draft = parse.drafts.single()
        assertEquals("Home", draft.name)
        assertEquals("http://portal.example/stalker_portal/c/", draft.url)
        assertEquals("00:1A:79:00:00:01", draft.mac)
        assertEquals("SYNTHSERIAL01", draft.serialNumber)
        assertEquals("AAAA1111BBBB2222", draft.deviceId)
        assertEquals("", draft.deviceId2)
        assertEquals("", draft.signature)
        assertEquals("MAG254", draft.stbType)
        assertEquals("2.20-IB-00", draft.hwVersion)
        assertEquals("218", draft.imageVersion)
    }

    @Test fun `unknown keys are ignored and non-string mapped values are absent`() {
        val json = backup(
            """{"name":"Home","portal_url":"http://portal.example/","mac_address":"00:1A:79:00:00:01","serial_number":12345,"device_id":true,"future_key":{"nested":1}}"""
        )
        val draft = parseStbEmuBackup(json).drafts.single()
        assertEquals("", draft.serialNumber)
        assertEquals("", draft.deviceId)
    }

    @Test fun `mac spellings canonicalize like bulk import`() {
        val dash = parseStbEmuBackup(backup(profile(mac = "00-1a-79-00-00-0a"))).drafts.single()
        assertEquals("00:1A:79:00:00:0A", dash.mac)
        val bare = parseStbEmuBackup(backup(profile(mac = "001A7900000B"))).drafts.single()
        assertEquals("00:1A:79:00:00:0B", bare.mac)
    }

    @Test fun `unrecognized stb model falls back to absent and non-numeric image version is dropped`() {
        val json = backup(
            """{"name":"Home","portal_url":"http://portal.example/","mac_address":"00:1A:79:00:00:01","stb_model":"weird model!","image_version":"0.2.16"}"""
        )
        val draft = parseStbEmuBackup(json).drafts.single()
        assertEquals("", draft.stbType)
        assertEquals("", draft.imageVersion)
    }

    @Test fun `missing portal or mac is a plain problem, never a guess`() {
        val parse = parseStbEmuBackup(backup(
            """{"name":"NoPortal","mac_address":"00:1A:79:00:00:01"}""",
            """{"name":"NoMac","portal_url":"http://portal.example/"}""",
            profile(name = "Good", mac = "00:1A:79:00:00:02"),
        ))
        assertNull(parse.fatal)
        assertEquals(1, parse.drafts.size)
        assertEquals(2, parse.problems.size)
        assertTrue(parse.problems[0].contains("NoPortal"))
        assertTrue(parse.problems[0].contains("no portal address"))
        assertTrue(parse.problems[1].contains("no MAC address"))
    }

    @Test fun `foreign and malformed files are refused plainly`() {
        for (text in listOf("", "not json", "[]", """{"settings":{}}""", """{"profiles":{}}""")) {
            val parse = parseStbEmuBackup(text)
            assertNotNull("expected fatal for: $text", parse.fatal)
            assertTrue(parse.drafts.isEmpty())
        }
        val empty = parseStbEmuBackup(backup())
        assertEquals("This backup has no profiles with a portal address and MAC address.", empty.fatal)
    }

    @Test fun `size and profile caps hold`() {
        val huge = parseStbEmuBackup(" ".repeat(STBEMU_MAX_TEXT_CHARS + 1))
        assertNotNull(huge.fatal)
        val many = (1..STBEMU_MAX_PROFILES + 5).joinToString(",") {
            profile(name = "P$it", mac = "00:1A:79:00:%02X:%02X".format(it / 256, it % 256))
        }
        val parse = parseStbEmuBackup(
            """{"metadata":{},"profiles":[$many]}""")
        assertEquals(STBEMU_MAX_PROFILES, parse.drafts.size)
        assertTrue(parse.problems.any { it.contains("Only the first") })
    }

    @Test fun `zip variant reads only profiles json in memory`() {
        val zip = zipOf(
            "settings.json" to """{"metadata":{},"settings":{"theme":"dark"}}""",
            "profiles.json" to backup(profile()),
            "remote_controls.json" to """{"metadata":{},"remoteControls":[]}""",
        )
        val parse = parseStbEmuBackupBytes(zip)
        assertNull(parse.fatal)
        assertEquals(1, parse.drafts.size)
        assertEquals("SYNTHSERIAL01", parse.drafts.single().serialNumber)
    }

    @Test fun `zip without profiles entry and non-zip bytes are refused`() {
        val noProfiles = zipOf("settings.json" to """{"metadata":{},"settings":{}}""")
        assertNotNull(parseStbEmuBackupBytes(noProfiles).fatal)
        assertNotNull(parseStbEmuBackupBytes("PK\u0003\u0004garbage".toByteArray()).fatal)
        // Standalone JSON bytes (2.x variant) parse through the same path.
        assertEquals(1, parseStbEmuBackupBytes(backup(profile()).toByteArray()).drafts.size)
    }

    @Test fun `zip caps are enforced while reading, not from declared sizes`() {
        // One entry over the per-entry cap (highly compressible, so
        // the archive itself stays small).
        val bomb = zipOf("profiles.json" to " ".repeat(STBEMU_MAX_ZIP_ENTRY_BYTES + 1))
        assertTrue(bomb.size < STBEMU_MAX_FILE_BYTES)
        assertNotNull(parseStbEmuBackupBytes(bomb).fatal)
        // Entry-count cap.
        val manyEntries = zipOf(*(1..STBEMU_MAX_ZIP_ENTRIES + 1)
            .map { "entry$it.json" to "{}" }.toTypedArray())
        assertNotNull(parseStbEmuBackupBytes(manyEntries).fatal)
        // Archive-size cap.
        assertNotNull(parseStbEmuBackupBytes(ByteArray(STBEMU_MAX_FILE_BYTES + 1)).fatal)
    }

    @Test fun `new profile preview carries mirrored identity and plain label`() {
        val preview = previewStbEmuImport(parseStbEmuBackup(backup(profile())), emptyList(), ids())
        assertNull(preview.fatal)
        val row = preview.rows.single() as StbEmuImportRow.New
        assertEquals("New profile — Home (portal.example)", row.label)
        assertEquals("SYNTHSERIAL01", row.provider.serialNumber)
        assertEquals("AAAA1111BBBB2222", row.provider.deviceId)
        assertEquals("MAG254", row.provider.stbType)
        assertEquals("2.20-IB-00", row.provider.hwVersion)
        assertEquals("218", row.provider.imageVersion)
    }

    @Test fun `nameless profile gets the bulk-import auto name`() {
        val json = backup(
            """{"portal_url":"http://portal.example/","mac_address":"00:1A:79:00:00:0C"}""")
        val row = previewStbEmuImport(parseStbEmuBackup(json), emptyList(), ids())
            .rows.single() as StbEmuImportRow.New
        assertEquals("portal.example · 0C", row.provider.name)
        assertEquals("MAG250", row.provider.stbType)
    }

    @Test fun `host and mac match updates identity in place preserving the profile`() {
        val existing = Provider(
            "keep-me", "Living room", "http://portal.example:8080/stalker_portal/c/",
            mac = "00:1A:79:00:00:01", username = "synthetic-user", password = "synthetic-pass",
            stbType = "MAG322",
        )
        val preview = previewStbEmuImport(parseStbEmuBackup(backup(profile())), listOf(existing), ids())
        val row = preview.rows.single() as StbEmuImportRow.Update
        assertEquals(
            "Update existing profile — Living room (device identity will be copied from StbEmu)",
            row.label)
        assertFalse(row.identityChanges)
        val updated = row.updated
        assertEquals("keep-me", updated.id)
        assertEquals("Living room", updated.name)
        // Stored address spelling wins; identity is mirrored.
        assertEquals("http://portal.example:8080/stalker_portal/c/", updated.url)
        assertEquals("SYNTHSERIAL01", updated.serialNumber)
        assertEquals("AAAA1111BBBB2222", updated.deviceId)
        assertEquals("MAG254", updated.stbType)
        // Credentials the backup does not carry are untouched.
        assertEquals("synthetic-user", updated.username)
        assertEquals("synthetic-pass", updated.password)
        // Apply replaces in place, same position.
        val applied = applyStbEmuImport(listOf(existing), preview)
        assertEquals(listOf(updated), applied)
    }

    @Test fun `changing a non-blank identity is flagged in the preview`() {
        val existing = Provider(
            "keep-me", "Living room", "http://portal.example/stalker_portal/c/",
            mac = "00:1A:79:00:00:01", serialNumber = "OLDSERIAL99", deviceId = "OLDDEVICEID99",
        )
        val row = previewStbEmuImport(parseStbEmuBackup(backup(profile())), listOf(existing), ids())
            .rows.single() as StbEmuImportRow.Update
        assertTrue(row.identityChanges)
        assertTrue(row.label.contains("device identity will change to match StbEmu"))
    }

    @Test fun `absent backup model keeps the existing model on update`() {
        val existing = Provider(
            "keep-me", "Living room", "http://portal.example/",
            mac = "00:1A:79:00:00:01", stbType = "MAG322",
        )
        val json = backup(
            """{"name":"Home","portal_url":"http://portal.example/","mac_address":"00:1A:79:00:00:01","serial_number":"SYNTHSERIAL01"}""")
        val row = previewStbEmuImport(parseStbEmuBackup(json), listOf(existing), ids())
            .rows.single() as StbEmuImportRow.Update
        assertEquals("MAG322", row.updated.stbType)
    }

    @Test fun `same mac on another host and another mac on same host are new profiles`() {
        val existing = Provider(
            "keep-me", "Living room", "http://portal.example/",
            mac = "00:1A:79:00:00:01",
        )
        val preview = previewStbEmuImport(parseStbEmuBackup(backup(
            profile(name = "OtherHost", url = "http://other.example/", mac = "00:1A:79:00:00:01"),
            profile(name = "Sibling", mac = "00:1A:79:00:00:02"),
        )), listOf(existing), ids())
        assertEquals(2, preview.rows.count { it is StbEmuImportRow.New })
        val applied = applyStbEmuImport(listOf(existing), preview)
        assertEquals(3, applied.size)
        assertEquals(existing, applied.first())
    }

    @Test fun `duplicate host and mac inside one backup imports once`() {
        val preview = previewStbEmuImport(
            parseStbEmuBackup(backup(profile(), profile(name = "Again"))), emptyList(), ids())
        assertEquals(1, preview.rows.count { it is StbEmuImportRow.New })
        val skip = preview.rows.filterIsInstance<StbEmuImportRow.Skip>().single()
        assertTrue(skip.label.contains("already in the backup"))
    }

    @Test fun `invalid portal details skip with the validation message`() {
        val preview = previewStbEmuImport(parseStbEmuBackup(backup(
            profile(name = "BadMac", mac = "not-a-mac"),
            profile(name = "BadUrl", url = "ftp://portal.example/", mac = "00:1A:79:00:00:02"),
        )), emptyList(), ids())
        assertEquals(2, preview.rows.count { it is StbEmuImportRow.Skip })
        assertEquals(0, preview.importable)
    }

    @Test fun `control characters are stripped from profile names`() {
        val json = backup(
            """{"name":"Ho\nme\u0007","portal_url":"http://portal.example/","mac_address":"00:1A:79:00:00:01"}""")
        assertEquals("Home", parseStbEmuBackup(json).drafts.single().name)
    }

    @Test fun `update for a vanished profile is dropped on apply`() {
        val existing = Provider(
            "keep-me", "Living room", "http://portal.example/",
            mac = "00:1A:79:00:00:01",
        )
        val preview = previewStbEmuImport(parseStbEmuBackup(backup(profile())), listOf(existing), ids())
        assertEquals(emptyList<Provider>(), applyStbEmuImport(emptyList(), preview))
    }
}
