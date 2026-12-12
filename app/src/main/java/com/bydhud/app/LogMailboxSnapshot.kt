package com.bydhud.app

import org.json.JSONObject

/** Only the public reply address may cross the log export boundary. Null means unknown or legacy. */
class LogMailboxSnapshot private constructor(val id: String?, val nickname: String?) {
    val active get() = id != null

    fun writeTo(target: JSONObject) {
        target.put("mailbox_active", active)
        target.put("mailbox_id", id)
        target.put("mailbox_nickname", nickname)
    }

    companion object {
        private val inactive = LogMailboxSnapshot(null, null)

        internal fun capture(ready: Boolean, account: MailAccount?, withdrawing: Boolean): LogMailboxSnapshot? =
            when {
                !ready -> null
                withdrawing || account?.active != true -> inactive
                else -> LogMailboxSnapshot(account.id, account.name)
            }

        @JvmStatic fun readFrom(source: JSONObject): LogMailboxSnapshot? {
            return when (source.opt("mailbox_active")) {
                false -> inactive
                true -> {
                    val id = source.opt("mailbox_id") as? String ?: return null
                    val nickname = source.opt("mailbox_nickname") as? String ?: return null
                    LogMailboxSnapshot(id, nickname)
                }
                else -> null
            }
        }
    }
}
