// Copyright (c) 2026 Shane Smith / Sassy Consulting LLC. All rights reserved.
// Proprietary source. This notice is Copyright Management Information (17 U.S.C. 1202); removal or alteration prohibited.
package com.sassyconsulting.sassytalkie

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class InviteLinkTest {

    private val id = "vIfFSl-6I1qQ4_fNrQ13Kw"
    private val key = "k3y_Value-1_k3y_Value-1_k3y_Value-1_k3y_Val"

    @Test
    fun httpsAppLinkParsesIdAndKey() {
        assertEquals(
            InviteLink.ParseResult.Valid(id, key),
            InviteLink.parse("https://relay.sassyconsultingllc.com/v/$id#$key"),
        )
    }

    @Test
    fun currentAndLegacySchemesParse() {
        assertEquals(
            InviteLink.ParseResult.Valid(id, key),
            InviteLink.parse("sassy-talks://v/$id#$key"),
        )
        assertEquals(
            InviteLink.ParseResult.Valid(id, key),
            InviteLink.parse("sassytalk://v/$id#$key"),
        )
    }

    @Test
    fun strippedFragmentIsMissingKeyNotMalformed() {
        assertEquals(
            InviteLink.ParseResult.MissingKey(id),
            InviteLink.parse("https://relay.sassyconsultingllc.com/v/$id"),
        )
        assertEquals(
            InviteLink.ParseResult.MissingKey(id),
            InviteLink.parse("sassy-talks://v/$id#"),
        )
    }

    @Test
    fun badIdOrKeyIsMalformed() {
        assertEquals(
            InviteLink.ParseResult.Malformed,
            InviteLink.parse("https://relay.sassyconsultingllc.com/v/short#$key"),
        )
        assertEquals(
            InviteLink.ParseResult.Malformed,
            InviteLink.parse("https://relay.sassyconsultingllc.com/v/$id/extra#$key"),
        )
        assertEquals(
            InviteLink.ParseResult.Malformed,
            InviteLink.parse("sassy-talks://join#$key"),
        )
    }

    @Test
    fun nonInviteLinksAreIgnored() {
        assertEquals(
            InviteLink.ParseResult.NotInvite,
            InviteLink.parse("https://relay.sassyconsultingllc.com/dl/apk"),
        )
        assertEquals(
            InviteLink.ParseResult.NotInvite,
            InviteLink.parse("https://example.com/v/$id#$key"),
        )
        assertEquals(InviteLink.ParseResult.NotInvite, InviteLink.parse(null))
        assertEquals(InviteLink.ParseResult.NotInvite, InviteLink.parse(""))
        assertFalse(InviteLink.isInviteShape("https://example.com/"))
        assertTrue(InviteLink.isInviteShape("sassy-talks://v/$id#$key"))
    }

    @Test
    fun failureCopyNeverAsksForCopyPaste() {
        for (failure in InviteLink.Failure.values()) {
            val msg = InviteLink.userMessage(failure).lowercase()
            assertFalse(msg, msg.contains("paste"))
            assertFalse(msg, msg.contains("enter code"))
            assertFalse(msg, msg.contains("copy"))
        }
        assertTrue(
            InviteLink.userMessage(InviteLink.Failure.ExpiredOrUsed)
                .contains("expired or was already used"),
        )
    }
}
