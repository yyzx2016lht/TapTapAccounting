package com.taostudio.tapaccounting.data.sync

import com.taostudio.tapaccounting.data.local.entity.Bill
import kotlin.math.round

/** 防重预检：多重集合计数，避免同单多件商品被误杀。纯 JVM 可测。 */
object SharedBillDedup {
    data class MergePreview(
        val localTotalCount: Int,
        val duplicateCount: Int,
        val uniqueToUploadCount: Int,
        val uniqueLocalBillIds: Set<Long>
    )

    fun fingerprint(bill: Bill): String {
        val cents = round(bill.amount * 100.0).toLong()
        return "${bill.time / 1000L}|${bill.type}|${bill.subType}|$cents|${bill.categoryName.trim()}|${bill.remark.trim()}"
    }

    fun preview(localBills: List<Bill>, remoteBills: List<Bill>): MergePreview {
        val remoteCounts = mutableMapOf<String, Int>()
        val remoteSharedIds = HashSet<String>()
        remoteBills.forEach { remote ->
            remote.sharedId?.let { remoteSharedIds.add(it) }
            val fp = fingerprint(remote)
            remoteCounts[fp] = (remoteCounts[fp] ?: 0) + 1
        }
        val uniqueIds = mutableSetOf<Long>()
        var duplicates = 0
        localBills.forEach { local ->
            val sid = local.sharedId
            if (sid != null && sid in remoteSharedIds) {
                duplicates++
                return@forEach
            }
            val fp = fingerprint(local)
            val remaining = remoteCounts[fp] ?: 0
            if (remaining > 0) {
                remoteCounts[fp] = remaining - 1
                duplicates++
            } else {
                uniqueIds.add(local.id)
            }
        }
        return MergePreview(
            localTotalCount = localBills.size,
            duplicateCount = duplicates,
            uniqueToUploadCount = uniqueIds.size,
            uniqueLocalBillIds = uniqueIds
        )
    }

    fun filterUniqueLocalBills(localBills: List<Bill>, remoteBills: List<Bill>): List<Bill> {
        val preview = preview(localBills, remoteBills)
        return localBills.filter { it.id in preview.uniqueLocalBillIds }
    }
}
