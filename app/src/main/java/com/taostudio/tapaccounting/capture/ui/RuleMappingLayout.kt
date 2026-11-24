package com.taostudio.tapaccounting.capture.ui

import com.taostudio.tapaccounting.capture.data.AssetMappingRule

internal data class AssetMappingSection(
    val assetName: String,
    val rules: List<AssetMappingRule>,
)

internal data class AssetMappingLayout(
    val hasAppAssets: Boolean,
    val activeSections: List<AssetMappingSection>,
    val archivedSections: List<AssetMappingSection>,
    val unmatchedRules: List<AssetMappingRule>,
    val fallbackSections: List<AssetMappingSection>,
)

internal fun buildAssetMappingLayout(
    rules: List<AssetMappingRule>,
    activeAssetNames: List<String>,
    archivedAssetNames: List<String>,
    query: String,
): AssetMappingLayout {
    val activeAssets = ArrayList<String>()
    val seenLower = HashSet<String>()
    activeAssetNames.forEach { raw ->
        val name = raw.trim()
        if (name.isNotEmpty() && seenLower.add(name.lowercase())) {
            activeAssets.add(name)
        }
    }
    val archivedAssets = ArrayList<String>()
    archivedAssetNames.forEach { raw ->
        val name = raw.trim()
        if (name.isNotEmpty() && seenLower.add(name.lowercase())) {
            archivedAssets.add(name)
        }
    }

    val hasAppAssets = activeAssets.isNotEmpty() || archivedAssets.isNotEmpty()
    val q = query.trim()

    if (!hasAppAssets) {
        val filtered = if (q.isEmpty()) {
            rules
        } else {
            rules.filter {
                it.pattern.contains(q, ignoreCase = true) ||
                    it.targetAssetName.contains(q, ignoreCase = true)
            }
        }
        val fallback = filtered
            .groupBy { it.targetAssetName.trim().ifBlank { "未命名账户" } }
            .map { (name, groupRules) -> AssetMappingSection(name, groupRules) }
        return AssetMappingLayout(
            hasAppAssets = false,
            activeSections = emptyList(),
            archivedSections = emptyList(),
            unmatchedRules = emptyList(),
            fallbackSections = fallback,
        )
    }

    val activeLookup = activeAssets.associateBy { it.lowercase() }
    val archivedLookup = archivedAssets.associateBy { it.lowercase() }
    val activeBuckets = LinkedHashMap<String, MutableList<AssetMappingRule>>()
    activeAssets.forEach { activeBuckets[it] = ArrayList() }
    val archivedBuckets = LinkedHashMap<String, MutableList<AssetMappingRule>>()
    archivedAssets.forEach { archivedBuckets[it] = ArrayList() }
    val unmatched = ArrayList<AssetMappingRule>()

    rules.forEach { rule ->
        val key = rule.targetAssetName.trim().lowercase()
        val activeCanonical = activeLookup[key]
        if (activeCanonical != null) {
            activeBuckets.getValue(activeCanonical).add(rule)
            return@forEach
        }
        val archivedCanonical = archivedLookup[key]
        if (archivedCanonical != null) {
            archivedBuckets.getValue(archivedCanonical).add(rule)
            return@forEach
        }
        unmatched.add(rule)
    }

    fun filterSections(
        orderedNames: List<String>,
        buckets: Map<String, List<AssetMappingRule>>,
    ): List<AssetMappingSection> {
        val result = ArrayList<AssetMappingSection>()
        orderedNames.forEach { name ->
            val groupRules = buckets[name].orEmpty()
            if (q.isEmpty()) {
                result.add(AssetMappingSection(name, groupRules))
            } else if (name.contains(q, ignoreCase = true)) {
                result.add(AssetMappingSection(name, groupRules))
            } else {
                val matchedRules = groupRules.filter {
                    it.pattern.contains(q, ignoreCase = true) ||
                        it.targetAssetName.contains(q, ignoreCase = true)
                }
                if (matchedRules.isNotEmpty()) {
                    result.add(AssetMappingSection(name, matchedRules))
                }
            }
        }
        return result
    }

    val filteredUnmatched = if (q.isEmpty()) {
        unmatched
    } else {
        unmatched.filter {
            it.pattern.contains(q, ignoreCase = true) ||
                it.targetAssetName.contains(q, ignoreCase = true)
        }
    }

    return AssetMappingLayout(
        hasAppAssets = true,
        activeSections = filterSections(activeAssets, activeBuckets),
        archivedSections = filterSections(archivedAssets, archivedBuckets),
        unmatchedRules = filteredUnmatched,
        fallbackSections = emptyList(),
    )
}
