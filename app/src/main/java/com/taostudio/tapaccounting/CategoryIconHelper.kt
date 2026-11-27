package com.taostudio.tapaccounting

import android.content.Context
import com.taostudio.tapaccounting.data.local.AppDatabase
import com.taostudio.tapaccounting.data.repository.CategoryRepository
import com.taostudio.tapaccounting.logic.CategoryIconUrlCache

object CategoryIconHelper {

    /**
     * 进程级 DB 分类树快照：按 [CategoryIcons.revision] 自动失效。
     *
     * 单次图标解析最多查一次 DB（两种类型树一次性取出），避免之前每个 type
     * 各查一次、共最多 4 次 `getCategoryTree` + 重复 `flatten` 的热点。
     */
    @Volatile
    private var treeSnapshotRevision = -1
    private var treeSnapshotZero: List<CategoryNode> = emptyList()
    private var treeSnapshotOne: List<CategoryNode> = emptyList()
    private val treeSnapshotLock = Any()

    /** 内置分类 JSON 永不变化：进程内只读一次。 */
    @Volatile
    private var builtinCache: List<CategoryNode>? = null

    /**
     * 从 Room 数据库中查找分类图标（suspend，需在协程 IO 上下文中调用）。
     *
     * 返回前统一过一遍 [withPlaceholderFallback]：任何走到「占位图 / 空图标」的分类，
     * 都会改用分类名首字生成的文字图标，保证界面上不再出现千篇一律的「···」。
     *
     * 结果写入 [CategoryIconUrlCache]（按 `type|name`，随 `revision` 整表失效），
     * 各列表页的预热/绑定缓存与之一致，`bumpRevision()` 时全仓统一失效。
     */
    suspend fun findCategoryIcon(ctx: Context, name: String, type: Int): String {
        val trimmed = name.trim()
        val cacheKey = CategoryIconUrlCache.key(trimmed, type)
        CategoryIconUrlCache.get(cacheKey)?.let { return it }

        val resolved = resolveCategoryIcon(ctx, trimmed, type)
        val display = withPlaceholderFallback(ctx, trimmed, resolved)
        CategoryIconUrlCache.put(cacheKey, display)
        return display
    }

    private suspend fun resolveCategoryIcon(ctx: Context, name: String, type: Int): String {
        if (type == 2 || name.contains("转账")) {
            return "android.resource://${ctx.packageName}/${R.drawable.ic_transfer}"
        }

        // 支持多种父子分隔符，取最后一段作为叶子名
        val parts = when {
            name.contains(" > ") -> name.split(" > ").map { it.trim() }
            name.contains(" - ") -> name.split(" - ").map { it.trim() }
            name.contains("/::/") -> name.split("/::/").map { it.trim() }
            name.contains("·")   -> name.split("·").map { it.trim() }
            else                 -> listOf(name.trim())
        }
        val leafName   = parts.last()
        val parentName = if (parts.size >= 2) parts[parts.size - 2] else ""

        val dbType = if (type == 1) 1 else 0
        val appContext = ctx.applicationContext
        val repo = CategoryRepository(AppDatabase.getDatabase(appContext).categoryDao())
        val resolvedCategory = repo.findCategoryByDisplayName(dbType, name)
        if (resolvedCategory != null) {
            // 返回分类自己的图标（含空值和三个点占位图）。
            // 外层 withPlaceholderFallback 会换成首字；这里若改返回父分类图标，
            // 子分类没有图标时会把父级的「···」原样显示出来。
            return resolvedCategory.iconId
        }

        // 两棵 DB 树一次取齐（revision  guard，见 treeSnapshot*），其余全走内存，不再逐个查库。
        val (dbTree, otherTree) = dbTrees(repo, dbType)

        var builtin = builtinCache
        if (builtin == null) {
            builtin = Prefs.loadDefaultFromRaw(appContext, Prefs.TYPE_INCOME) +
                Prefs.loadDefaultFromRaw(appContext, Prefs.TYPE_EXPENSE)
            builtinCache = builtin
        }

        return findIconInTrees(
            leafName = leafName,
            parentName = parentName,
            dbTree = dbTree,
            otherTree = otherTree,
            builtin = builtin
        ).orEmpty()
    }

    private suspend fun dbTrees(
        repo: CategoryRepository,
        dbType: Int
    ): Pair<List<CategoryNode>, List<CategoryNode>> {
        val startRevision = CategoryIcons.revision
        synchronized(treeSnapshotLock) {
            if (treeSnapshotRevision == startRevision) {
                return if (dbType == 0) {
                    treeSnapshotZero to treeSnapshotOne
                } else {
                    treeSnapshotOne to treeSnapshotZero
                }
            }
        }
        val treeZero = repo.getCategoryTree(0)
        val treeOne = repo.getCategoryTree(1)
        synchronized(treeSnapshotLock) {
            // 写回时只认开始时的 revision：加载期间若 bumpRevision，旧树直接丢弃，下次重取。
            if (CategoryIcons.revision == startRevision) {
                treeSnapshotZero = treeZero
                treeSnapshotOne = treeOne
                treeSnapshotRevision = startRevision
            }
        }
        return if (dbType == 0) treeZero to treeOne else treeOne to treeZero
    }

    /**
     * 纯内存的图标查找：DB 树/内置树都由调用方一次备齐。
     *
     * 与 [resolveCategoryIcon] 同口径（叶子 → 跨类型叶子 → 父类 → 内置精确 → 内置模糊 →
     * 三餐兜底），抽出来是为了可单测；改动这里必须同步跑单测。
     */
    internal fun findIconInTrees(
        leafName: String,
        parentName: String,
        dbTree: List<CategoryNode>,
        otherTree: List<CategoryNode>,
        builtin: List<CategoryNode>
    ): String? {
        fun searchRecursive(list: List<CategoryNode>, target: String): String? {
            for (node in list) {
                if (node.name.trim() == target && node.icon.isNotEmpty()) return node.icon
                val sub = searchRecursive(node.subs, target)
                if (!sub.isNullOrEmpty()) return sub
            }
            return null
        }

        // 1. 先按叶子名在 DB 对应类型树中查找
        var icon = searchRecursive(dbTree, leafName)
        if (!icon.isNullOrEmpty()) return icon

        // 2. 再在另一种类型树中找（容错）
        icon = searchRecursive(otherTree, leafName)
        if (!icon.isNullOrEmpty()) return icon

        // 3. 如果有父类名，用父类名查一遍（子分类没有自己图标时，显示父类图标）
        if (parentName.isNotEmpty()) {
            icon = searchRecursive(dbTree, parentName)
            if (!icon.isNullOrEmpty()) return icon
            icon = searchRecursive(otherTree, parentName)
            if (!icon.isNullOrEmpty()) return icon
        }

        // 4. 在内置 JSON 中精确匹配叶子名
        icon = searchRecursive(builtin, leafName)
        if (!icon.isNullOrEmpty()) return icon

        // 5. 在内置 JSON 中精确匹配父类名
        if (parentName.isNotEmpty()) {
            icon = searchRecursive(builtin, parentName)
            if (!icon.isNullOrEmpty()) return icon
        }

        // 6. 模糊匹配
        val flat = mutableListOf<CategoryNode>()
        fun flatten(list: List<CategoryNode>) { list.forEach { flat.add(it); flatten(it.subs) } }
        flatten(builtin)

        val matchTarget = if (leafName.isNotEmpty()) leafName else ""
        if (matchTarget.isNotEmpty()) {
            val match = flat.filter { matchTarget.contains(it.name) || it.name.contains(matchTarget) }
                .sortedByDescending { it.name.length }.firstOrNull()
            if (match != null && match.icon.isNotEmpty()) return match.icon
        }

        if (leafName.contains("早") || leafName.contains("午") || leafName.contains("晚") || leafName.contains("饭")) {
            flat.find { it.name.contains("三餐") || it.name.contains("餐饮") }?.let { return it.icon }
        }
        return null
    }

    /** 兜底：结果是占位图或空值时，用分类名的首字生成文字图标（规则见 [CategoryIcons]）。 */
    private fun withPlaceholderFallback(ctx: Context, name: String, resolved: String): String =
        CategoryIcons.resolveDisplayIcon(ctx, resolved, name)
}
