package com.taostudio.tapaccounting.data.sync

import android.content.Context
import org.json.JSONObject

/** V2 同步本地状态：ETag 缓存 + 已应用的分片哈希，用于 304 跳过与增量 diff。 */
object SharedV2StateStore {
    private const val PREFS = "shared_sync_v2_state"

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun metaKey(ledgerUuid: String) = "${ledgerUuid}_meta_etag"

    private fun headKey(ledgerUuid: String, memberId: String) =
        "${ledgerUuid}_head_etag_$memberId"

    private fun monthsKey(ledgerUuid: String, memberId: String) =
        "${ledgerUuid}_months_$memberId"

    private fun budgetsKey(ledgerUuid: String, memberId: String) =
        "${ledgerUuid}_budgets_hash_$memberId"

    fun getMetaEtag(context: Context, ledgerUuid: String): String? =
        prefs(context).getString(metaKey(ledgerUuid), null)

    fun setMetaEtag(context: Context, ledgerUuid: String, etag: String?) {
        prefs(context).edit().apply {
            if (etag == null) remove(metaKey(ledgerUuid)) else putString(metaKey(ledgerUuid), etag)
        }.apply()
    }

    fun getMemberHeadEtag(context: Context, ledgerUuid: String, memberId: String): String? =
        prefs(context).getString(headKey(ledgerUuid, memberId), null)

    fun setMemberHeadEtag(context: Context, ledgerUuid: String, memberId: String, etag: String?) {
        prefs(context).edit().apply {
            val key = headKey(ledgerUuid, memberId)
            if (etag == null) remove(key) else putString(key, etag)
        }.apply()
    }

    fun getMemberMonthHashes(
        context: Context,
        ledgerUuid: String,
        memberId: String
    ): Map<String, String> = runCatching {
        val raw = prefs(context).getString(monthsKey(ledgerUuid, memberId), null)
            ?: return emptyMap()
        val json = JSONObject(raw)
        buildMap {
            json.keys().forEach { key -> put(key, json.optString(key)) }
        }
    }.getOrDefault(emptyMap())

    fun setMemberMonthHashes(
        context: Context,
        ledgerUuid: String,
        memberId: String,
        hashes: Map<String, String>
    ) {
        val json = JSONObject()
        hashes.forEach { (key, value) -> json.put(key, value) }
        prefs(context).edit()
            .putString(monthsKey(ledgerUuid, memberId), json.toString())
            .apply()
    }

    fun getMemberBudgetsHash(context: Context, ledgerUuid: String, memberId: String): String? =
        prefs(context).getString(budgetsKey(ledgerUuid, memberId), null)

    fun setMemberBudgetsHash(
        context: Context,
        ledgerUuid: String,
        memberId: String,
        hash: String?
    ) {
        prefs(context).edit().apply {
            val key = budgetsKey(ledgerUuid, memberId)
            if (hash == null) remove(key) else putString(key, hash)
        }.apply()
    }

    fun clearLedger(context: Context, ledgerUuid: String) {
        val all = prefs(context).all
        val editor = prefs(context).edit()
        all.keys.filter { it.startsWith("${ledgerUuid}_") }.forEach(editor::remove)
        editor.apply()
    }
}
