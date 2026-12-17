// Copyright (c) 2026 Shane Smith / Sassy Consulting LLC. All rights reserved.
// Proprietary source. This notice is Copyright Management Information (17 U.S.C. 1202); removal or alteration prohibited.
package com.sassyconsulting.sassytalkie

import java.net.URI

/**
 * Pure invite-link parsing and user-facing failure copy.
 *
 * Kept free of android.* types so the routing rules are JVM-unit-testable
 * (android.net.Uri is a stub in unit tests). MainActivity (cold + warm VIEW
 * intents) and SessionShareLink (fetch + decrypt) both delegate here, so the
 * https App Link, the current custom scheme, and the legacy scheme can never
 * drift apart in what they accept.
 *
 * Invite shapes (key is always the #fragment, never sent to a server):
 *   https://relay.sassyconsultingllc.com/v/<id>#<key>   verified App Link
 *   sassy-talks://v/<id>#<key>                          current scheme
 *   sassytalk://v/<id>#<key>                            legacy scheme, inbound only
 */
object InviteLink {

    const val RELAY_HOST = "relay.sassyconsultingllc.com"
    const val APP_SCHEME = "sassy-talks"
    const val LEGACY_APP_SCHEME = "sassytalk"

    // Worker share id: base64url, 16-64 chars (share.js ID_RE).
    private val SHARE_ID_RE = Regex("^[A-Za-z0-9_-]{16,64}$")
    // AES key as base64url (unpadded in minted links; tolerate padding).
    private val KEY_RE = Regex("^[A-Za-z0-9_-]+={0,2}$")

    fun isAppScheme(scheme: String?): Boolean =
        scheme?.lowercase() == APP_SCHEME || scheme?.lowercase() == LEGACY_APP_SCHEME

    sealed class ParseResult {
        data class Valid(val id: String, val key: String) : ParseResult()

        /** Well-formed invite id, but the #key fragment was stripped in transit. */
        data class MissingKey(val id: String) : ParseResult()

        /** Looks like an invite (right host/scheme) but the id/key is not usable. */
        object Malformed : ParseResult()

        /** Not an invite link at all; callers should ignore it. */
        object NotInvite : ParseResult()
    }

    fun parse(raw: String?): ParseResult {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return ParseResult.NotInvite
        val uri = try {
            URI(text)
        } catch (_: Throwable) {
            return ParseResult.NotInvite
        }
        val scheme = uri.scheme?.lowercase() ?: return ParseResult.NotInvite
        val host = uri.host?.lowercase()
        val path = uri.path ?: ""

        val id: String = when {
            scheme == "https" && host == RELAY_HOST -> {
                if (!path.startsWith("/v/")) return ParseResult.NotInvite
                path.removePrefix("/v/")
            }
            isAppScheme(scheme) && host == "v" -> path.removePrefix("/")
            // Right scheme, wrong host: an invite-shaped tap we should explain,
            // not silently swallow (e.g. a mangled sassy-talks://join link).
            isAppScheme(scheme) -> return ParseResult.Malformed
            else -> return ParseResult.NotInvite
        }

        if (!SHARE_ID_RE.matches(id)) return ParseResult.Malformed
        val key = uri.fragment?.takeIf { it.isNotEmpty() }
            ?: return ParseResult.MissingKey(id)
        if (!KEY_RE.matches(key)) return ParseResult.Malformed
        return ParseResult.Valid(id, key)
    }

    /** True when [raw] is invite-shaped, even if broken — the app should explain it. */
    fun isInviteShape(raw: String?): Boolean = parse(raw) !is ParseResult.NotInvite

    enum class Failure {
        MissingKey,
        ExpiredOrUsed,
        Malformed,
        Network,
        RateLimited,
        Server,
        DecryptFailed,
        ImportFailed,
        Unknown,
    }

    /**
     * What the recipient sees. Every message ends at an action that is a tap,
     * never a copy/paste step: a fresh invite link opens straight into the room.
     */
    fun userMessage(failure: Failure): String = when (failure) {
        Failure.MissingKey ->
            "This invite link is incomplete — the part after # was lost on the way here. " +
                "Ask the sender to send the invite again, then tap the new link to join the room."
        Failure.ExpiredOrUsed ->
            "This invite has expired or was already used. " +
                "Ask the sender for a new invite, then tap it to join the room."
        Failure.Malformed ->
            "This invite link isn't valid. Ask the sender for a new invite, " +
                "then tap it to join the room."
        Failure.Network ->
            "Couldn't reach the relay to open this invite. Check your connection, " +
                "then tap the invite link again."
        Failure.RateLimited ->
            "Too many invite attempts right now. Wait a minute, then tap the invite link again."
        Failure.Server ->
            "The relay couldn't open this invite. Wait a moment, then tap the invite link again."
        Failure.DecryptFailed ->
            "This invite couldn't be decrypted — it may have been altered in transit. " +
                "Ask the sender for a new invite, then tap it to join the room."
        Failure.ImportFailed ->
            "The invite opened but the session couldn't be loaded. " +
                "Ask the sender for a new invite, then tap it to join the room."
        Failure.Unknown ->
            "This invite couldn't be opened. Ask the sender for a new invite, " +
                "then tap it to join the room."
    }
}
