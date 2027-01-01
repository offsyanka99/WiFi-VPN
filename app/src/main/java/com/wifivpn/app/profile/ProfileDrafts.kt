package com.wifivpn.app.profile

import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Hands an import draft (which may hold secrets) to the editor in memory only, never as an
 * Intent extra: extras can end up in saved instance state and recents.
 */
object ProfileDrafts {
    private val drafts = ConcurrentHashMap<String, Pair<ProfileDraft, String?>>()

    fun put(draft: ProfileDraft, reason: String?): String {
        val token = UUID.randomUUID().toString()
        drafts.clear()
        drafts[token] = draft to reason
        return token
    }

    fun take(token: String?): Pair<ProfileDraft, String?>? = token?.let { drafts.remove(it) }
}
