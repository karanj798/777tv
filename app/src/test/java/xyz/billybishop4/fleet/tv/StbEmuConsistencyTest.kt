package xyz.billybishop4.fleet.tv

import java.io.IOException
import java.net.SocketTimeoutException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Post-import consistency check: read-back equality, wire-identity
 * equality, verdict wording, and Verify outcome wording. Fixtures
 * are synthetic — invented hosts, MACs, serials and device IDs only.
 * Verdicts name fields, never values; several tests pin that.
 */
class StbEmuConsistencyTest {
    private fun draft(
        url: String = "http://portal.example/stalker_portal/c/",
        mac: String = "00:1A:79:00:00:01",
        serialNumber: String = "SYNTHSERIAL01",
        deviceId: String = "AAAA1111BBBB2222",
        deviceId2: String = "CCCC3333DDDD4444",
        signature: String = "SIGSYNTH01",
        stbType: String = "MAG254",
    ) = StbEmuProfileDraft(
        name = "Home", url = url, mac = mac, serialNumber = serialNumber,
        deviceId = deviceId, deviceId2 = deviceId2, signature = signature,
        stbType = stbType, hwVersion = "2.20-IB-00", imageVersion = "218",
    )

    /** The validated outcome import would write for [draft] as a new profile. */
    private fun expected(draft: StbEmuProfileDraft = draft()) = Provider(
        id = "p1", name = "Home", url = draft.url, mac = draft.mac,
        serialNumber = draft.serialNumber, deviceId = draft.deviceId,
        deviceId2 = draft.deviceId2, signature = draft.signature,
        stbType = draft.stbType.ifBlank { "MAG250" },
        hwVersion = draft.hwVersion, imageVersion = draft.imageVersion,
    )

    @Test fun `exact import matches on both layers`() {
        val result = checkStbEmuConsistency(expected(), expected(), draft())
        assertTrue(result.matches)
        assertEquals(emptyList<String>(), result.readBackMismatches)
        assertEquals(emptyList<String>(), result.wireMismatches)
        assertEquals(emptyList<String>(), result.wireExtras)
        assertEquals("Identity matches StbEmu backup.", stbEmuConsistencyVerdict(result))
    }

    @Test fun `each read-back field mismatch is named`() {
        val cases = listOf(
            expected().copy(url = "http://other.example/stalker_portal/c/") to "portal address",
            expected().copy(mac = "00:1A:79:00:00:02") to "MAC address",
            expected().copy(serialNumber = "OTHERSERIAL99") to "serial number",
            expected().copy(deviceId = "FFFF9999EEEE8888") to "device ID",
            expected().copy(deviceId2 = "FFFF9999EEEE8888") to "device ID 2",
            expected().copy(signature = "OTHERSIG99") to "signature",
            expected().copy(stbType = "MAG322") to "STB model",
        )
        for ((stored, field) in cases) {
            val result = checkStbEmuConsistency(stored, expected(), draft())
            assertFalse("$field should not match", result.matches)
            assertEquals("$field read-back", listOf(field), result.readBackMismatches)
        }
    }

    @Test fun `identity read-back mismatches also surface on the wire layer`() {
        val stored = expected().copy(serialNumber = "OTHERSERIAL99", deviceId = "")
        val result = checkStbEmuConsistency(stored, expected(), draft())
        assertEquals(listOf("serial number", "device ID"), result.readBackMismatches)
        assertEquals(listOf("serial number", "device ID"), result.wireMismatches)
        assertEquals(
            "Saved profile differs from the backup: serial number, device ID. " +
                "What 777tv sends differs too: serial number, device ID.",
            stbEmuConsistencyVerdict(result),
        )
    }

    @Test fun `update keeping the stored address spelling is not a mismatch`() {
        // Same host, different scheme/port/path: import deliberately
        // keeps the working stored spelling on an update.
        val stored = expected().copy(url = "https://portal.example:8443/c/")
        val result = checkStbEmuConsistency(stored, stored, draft())
        assertTrue(result.matches)
    }

    @Test fun `write landing with a different address than expected is a mismatch`() {
        val stored = expected().copy(url = "https://portal.example:8443/c/")
        val result = checkStbEmuConsistency(stored, expected(), draft())
        assertEquals(listOf("portal address"), result.readBackMismatches)
    }

    @Test fun `absent backup model checks against the expected outcome only`() {
        val noModel = draft(stbType = "")
        // New profile: default model applied and stored.
        assertTrue(checkStbEmuConsistency(expected(noModel), expected(noModel), noModel).matches)
        // Update: hand-set model kept.
        val kept = expected(noModel).copy(stbType = "MAG322")
        assertTrue(checkStbEmuConsistency(kept, kept, noModel).matches)
        // Write diverged from the expected outcome.
        val diverged = checkStbEmuConsistency(kept, expected(noModel), noModel)
        assertEquals(listOf("STB model"), diverged.readBackMismatches)
    }

    @Test fun `blank backup identity matches blank stored identity`() {
        val blank = draft(serialNumber = "", deviceId = "", deviceId2 = "", signature = "")
        val result = checkStbEmuConsistency(expected(blank), expected(blank), blank)
        assertTrue(result.matches)
        assertEquals(emptyList<String>(), result.wireMismatches)
    }

    @Test fun `identity present in storage but blank in backup is a mismatch on both layers`() {
        val blank = draft(serialNumber = "")
        val stored = expected(blank).copy(serialNumber = "LEFTOVERSERIAL1")
        val result = checkStbEmuConsistency(stored, expected(blank), blank)
        assertEquals(listOf("serial number"), result.readBackMismatches)
        assertEquals(listOf("serial number"), result.wireMismatches)
    }

    @Test fun `mac comparison is normalization aware`() {
        val stored = expected().copy(mac = "00-1a-79-00-00-01")
        assertTrue(checkStbEmuConsistency(stored, expected(), draft()).matches)
    }

    @Test fun `pre-existing hw version 2 and pin are a note, not a mismatch`() {
        val stored = expected().copy(hwVersion2 = "1.7-BD-00", pin = "1234")
        val result = checkStbEmuConsistency(stored, expected(), draft())
        assertTrue(result.matches)
        assertEquals(listOf("HW Version 2", "PIN"), result.wireExtras)
        assertEquals(
            "Identity matches StbEmu backup. Also sending HW Version 2, PIN saved earlier.",
            stbEmuConsistencyVerdict(result),
        )
    }

    @Test fun `wire identity is exactly what the session sends`() {
        // The check compares against wireIdentity(); pin its shape so
        // a future filtering change is a deliberate, visible edit.
        assertEquals(
            mapOf(
                "sn" to "SYNTHSERIAL01", "device_id" to "AAAA1111BBBB2222",
                "device_id2" to "CCCC3333DDDD4444", "signature" to "SIGSYNTH01",
            ),
            wireIdentity(expected()),
        )
        assertEquals(emptyMap<String, String>(), wireIdentity(Provider("x", "X", "http://portal.example/")))
        // Trimmed exactly as validatedPortal + the wire would send:
        // padded values present trimmed, whitespace-only presents absent.
        assertEquals(
            mapOf("sn" to "SYNTHSERIAL01"),
            wireIdentity(Provider("x", "X", "http://portal.example/",
                serialNumber = "  SYNTHSERIAL01  ", deviceId = "   ")),
        )
    }

    @Test fun `verdict wording for every branch`() {
        assertEquals("Identity matches StbEmu backup.",
            stbEmuConsistencyVerdict(StbEmuConsistency(emptyList(), emptyList(), emptyList())))
        assertEquals("Saved profile differs from the backup: MAC address.",
            stbEmuConsistencyVerdict(StbEmuConsistency(listOf("MAC address"), emptyList(), emptyList())))
        assertEquals("Saved profile matches, but what 777tv sends differs: device ID.",
            stbEmuConsistencyVerdict(StbEmuConsistency(emptyList(), listOf("device ID"), emptyList())))
        assertEquals(
            "Saved profile differs from the backup: serial number. " +
                "What 777tv sends differs too: serial number. Also sending PIN saved earlier.",
            stbEmuConsistencyVerdict(StbEmuConsistency(listOf("serial number"), listOf("serial number"), listOf("PIN"))),
        )
    }

    @Test fun `verdicts never contain credential values`() {
        val stored = expected().copy(serialNumber = "OTHERSERIAL99", deviceId = "FFFF9999EEEE8888", pin = "9876")
        val verdict = stbEmuConsistencyVerdict(checkStbEmuConsistency(stored, expected(), draft()))
        for (secret in listOf("SYNTHSERIAL01", "OTHERSERIAL99", "AAAA1111BBBB2222", "FFFF9999EEEE8888", "9876", "portal.example"))
            assertFalse("verdict leaked $secret", verdict.contains(secret))
    }

    @Test fun `verify outcome wording for every verdict class`() {
        assertEquals("Connected — the portal accepted this device identity.",
            stbEmuVerifyOutcomeText(null))
        assertEquals("The portal rejected this account or device.",
            stbEmuVerifyOutcomeText(PortalProfileRejectedException()))
        assertEquals("The portal denied access for this account or device.",
            stbEmuVerifyOutcomeText(PortalDeniedException()))
        assertEquals("Portal authorization failed — the portal did not accept this sign-in.",
            stbEmuVerifyOutcomeText(PortalAuthFailedException()))
        assertEquals("The portal is rate-limiting sign-ins. Wait a bit and try again.",
            stbEmuVerifyOutcomeText(HttpFailure(429)))
        assertEquals("The portal answered with an error. Try again.",
            stbEmuVerifyOutcomeText(HttpFailure(500)))
        assertEquals("The portal took too long to answer. Try again.",
            stbEmuVerifyOutcomeText(SocketTimeoutException()))
        assertEquals("No Stalker API was found at this portal address.",
            stbEmuVerifyOutcomeText(UserMessage("No Stalker API was found at this portal address.")))
        assertEquals("Couldn't reach the portal. Check the connection and try again.",
            stbEmuVerifyOutcomeText(IOException("boom")))
    }

    @Test fun `verify outcome never carries a raw portal reply snippet`() {
        // The invalid-response errors append up to 120 chars of the
        // raw portal body; an echoing portal could put imported
        // identity values in it. The report must never show it.
        val outcome = stbEmuVerifyOutcomeText(UserMessage(
            "The portal returned an invalid response. Check the portal address." +
                REPLY_SNIPPET_MARKER + "sn=SYNTHSERIAL01 device_id=AAAA1111BBBB2222\""))
        assertEquals("The portal returned an invalid response. Check the portal address.", outcome)
        assertFalse(outcome.contains("SYNTHSERIAL01"))
        assertFalse(outcome.contains("Reply begins"))
    }
}
