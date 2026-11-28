package com.taostudio.tapaccounting

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Release-only 回归护栏：`app/proguard-rules.pro` 里的 Gson/Retrofit keep 规则一旦被删，
 * R8 会在 release 包重命名字段或类，单测与 debug 包全绿，但备份/同步/邀请码会静默丢数据。
 *
 * 这里只做静态文本断言，不启动 R8；真正的构建验证由 `assembleRelease` 负责。
 */
class ProguardGsonRulesTest {

    private val rulesText: String by lazy {
        val candidates = listOf(
            File("proguard-rules.pro"),
            File("app/proguard-rules.pro"),
            File("../proguard-rules.pro")
        )
        val file = candidates.firstOrNull { it.isFile }
            ?: error("proguard-rules.pro not found from ${File(".").absolutePath}")
        file.readText()
    }

    /** 所有 `-keep class/interface <target>` 的目标，含通配符写法。 */
    private val keepTargets: List<String> by lazy {
        rulesText.lineSequence()
            .map { it.substringBefore('#').trim() }
            .filter { line ->
                val directive = line.substringBefore(' ')
                directive == "-keep" || directive.startsWith("-keep,")
            }
            .mapNotNull { line ->
                Regex("""(?:^|\s)(?:class|interface)\s+(\S+)""")
                    .find(line)
                    ?.groupValues
                    ?.get(1)
            }
            .toList()
    }

    /** `-keepattributes` 声明的属性名集合（大小写不敏感）。 */
    private val keptAttributes: Set<String> by lazy {
        rulesText.lineSequence()
            .filter { it.trimStart().startsWith("-keepattributes") }
            .flatMap { line -> line.substringAfter("-keepattributes").split(',') }
            .map { it.trim().removeSuffix(";") }
            .filter { it.isNotEmpty() }
            .toSet()
    }

    /** 主源码全文，用于校验 keep 目标没有拼错类名。 */
    private val mainSources: String by lazy {
        val root = listOf(
            File("src/main/java"),
            File("app/src/main/java"),
            File("../src/main/java")
        ).firstOrNull { it.isDirectory }
            ?: error("main source set not found from ${File(".").absolutePath}")
        root.walkTopDown()
            .filter { it.isFile && (it.extension == "kt" || it.extension == "java") }
            .joinToString(separator = "\n") { it.readText() }
    }

    /** 精确类名、`pkg.**`、`Outer$*` 都算覆盖。 */
    private fun isCovered(fqcn: String): Boolean = keepTargets.any { target ->
        when {
            target == fqcn -> true
            target == "*" -> false
            target.endsWith(".**") -> fqcn.startsWith(target.removeSuffix("**"))
            target.endsWith("$*") -> fqcn.startsWith(target.removeSuffix("*"))
            target.endsWith(".*") -> {
                val packagePrefix = target.removeSuffix("*")
                fqcn.startsWith(packagePrefix) &&
                    !fqcn.removePrefix(packagePrefix).contains('.')
            }
            else -> false
        }
    }

    private fun declaredInSource(fqcn: String): Boolean {
        val simpleName = fqcn.substringAfterLast('.')
        val declaration = Regex(
            """\b(?:data\s+class|value\s+class|enum\s+class|sealed\s+class|sealed\s+interface|class|object|interface)\s+""" +
                Regex.escape(simpleName) + """\b"""
        )
        return declaration.containsMatchIn(mainSources)
    }

    private val gsonDtos = listOf(
        // 共享账本同步协议
        "com.taostudio.tapaccounting.data.sync.protocol.Manifest",
        "com.taostudio.tapaccounting.data.sync.protocol.ManifestMember",
        "com.taostudio.tapaccounting.data.sync.protocol.Operation",
        "com.taostudio.tapaccounting.data.sync.protocol.BudgetPayload",
        // 共享账本 V2 分片与快照
        "com.taostudio.tapaccounting.data.sync.SharedCategoryHint",
        "com.taostudio.tapaccounting.data.sync.SharedMemberHead",
        "com.taostudio.tapaccounting.data.sync.SharedMonthShard",
        "com.taostudio.tapaccounting.data.sync.SharedBudgetRecord",
        "com.taostudio.tapaccounting.data.sync.SharedBudgetShard",
        "com.taostudio.tapaccounting.data.sync.SharedBillSnapshot",
        "com.taostudio.tapaccounting.data.sync.SharedInvite",
        // 备份/恢复 DTO
        "com.taostudio.tapaccounting.data.backup.SharedLedgerBackup",
        "com.taostudio.tapaccounting.data.backup.SharedMemberBackup",
        "com.taostudio.tapaccounting.data.backup.PendingSyncQueueBackup",
        "com.taostudio.tapaccounting.data.backup.PendingSyncOperationBackup",
        "com.taostudio.tapaccounting.data.backup.SyncedRemoteFileBackup",
        "com.taostudio.tapaccounting.data.backup.SharedRecoverySecret",
        "com.taostudio.tapaccounting.data.backup.InvestmentDraftRecordBackup",
        "com.taostudio.tapaccounting.data.backup.InvestmentDraftItemBackup",
        "com.taostudio.tapaccounting.data.backup.BackupV2Manifest",
        "com.taostudio.tapaccounting.data.backup.BackupV2Module",
        // 直接拼进 AI prompt 的 JSON 片段
        "com.taostudio.tapaccounting.PromptCategoryOption",
        "com.taostudio.tapaccounting.PromptBookOption",
        // 内置分类原始 JSON
        "com.taostudio.tapaccounting.BuiltInCategory"
    )

    private val roomJsonEntities = listOf(
        "com.taostudio.tapaccounting.data.local.entity.Asset",
        "com.taostudio.tapaccounting.data.local.entity.Bill",
        "com.taostudio.tapaccounting.data.local.entity.DeletedBill",
        "com.taostudio.tapaccounting.data.local.entity.InvestmentLot",
        "com.taostudio.tapaccounting.data.local.entity.Category",
        "com.taostudio.tapaccounting.data.local.entity.AccountingRule",
        "com.taostudio.tapaccounting.data.local.entity.AiRule",
        "com.taostudio.tapaccounting.data.local.entity.ChatMessage",
        "com.taostudio.tapaccounting.data.local.entity.Budget",
        "com.taostudio.tapaccounting.data.local.entity.RecurringPattern",
        "com.taostudio.tapaccounting.data.local.entity.Book",
        "com.taostudio.tapaccounting.data.local.entity.SharedLedger",
        "com.taostudio.tapaccounting.data.local.entity.SharedMember",
        "com.taostudio.tapaccounting.data.local.entity.SyncOperation",
        "com.taostudio.tapaccounting.data.local.entity.SyncQueue",
        "com.taostudio.tapaccounting.data.local.entity.SyncedRemoteFile"
    )

    private val retrofitDtos = listOf(
        "com.taostudio.tapaccounting.SiliconFlowApi",
        "com.taostudio.tapaccounting.ChatRequest",
        "com.taostudio.tapaccounting.Message",
        "com.taostudio.tapaccounting.MultimodalMessage",
        "com.taostudio.tapaccounting.ContentPart",
        "com.taostudio.tapaccounting.ImageUrl",
        "com.taostudio.tapaccounting.MessageUnion",
        "com.taostudio.tapaccounting.MessageUnionSerializer",
        "com.taostudio.tapaccounting.ResponseFormat",
        "com.taostudio.tapaccounting.ChatResponse",
        "com.taostudio.tapaccounting.Choice",
        "com.taostudio.tapaccounting.AudioResponse",
        "com.taostudio.tapaccounting.ModelsResponse",
        "com.taostudio.tapaccounting.ModelItem"
    )

    @Test
    fun `generic signatures and inner classes are kept`() {
        listOf("Signature", "InnerClasses").forEach { attribute ->
            assertTrue(
                "proguard-rules.pro must keep $attribute for Gson TypeToken/Retrofit generics",
                keptAttributes.any { it.equals(attribute, ignoreCase = true) }
            )
        }
    }

    @Test
    fun `release stack traces keep source file and line numbers`() {
        listOf("SourceFile", "LineNumberTable").forEach { attribute ->
            assertTrue(
                "proguard-rules.pro must keep $attribute so release crash stacks have real line numbers",
                keptAttributes.any { it.equals(attribute, ignoreCase = true) }
            )
        }
    }

    @Test
    fun `gson TypeToken subclasses are kept`() {
        assertTrue(
            "TypeToken subclasses must survive R8, otherwise generic fromJson() loses its type",
            rulesText.contains("-keep class * extends com.google.gson.reflect.TypeToken")
        )
        assertTrue(
            "com.google.gson.reflect.TypeToken itself must be kept",
            isCovered("com.google.gson.reflect.TypeToken")
        )
    }

    @Test
    fun `retrofit http methods keep their generic signatures`() {
        assertTrue(
            "Retrofit suspend/HTTP annotated interface methods must keep signatures",
            rulesText.contains("@retrofit2.http.* <methods>;")
        )
        assertTrue(
            "kotlin.coroutines.Continuation must be kept for Retrofit suspend calls",
            isCovered("kotlin.coroutines.Continuation")
        )
    }

    @Test
    fun `all gson dto classes are kept`() {
        val missing = gsonDtos.filterNot(::isCovered)
        assertTrue(
            "Missing -keep for Gson DTOs (release would silently lose fields): $missing",
            missing.isEmpty()
        )
    }

    @Test
    fun `room entities serialized by backup are kept`() {
        val missing = roomJsonEntities.filterNot(::isCovered)
        assertTrue(
            "Missing -keep for backup/Room entities: $missing",
            missing.isEmpty()
        )
    }

    @Test
    fun `retrofit dto classes are kept`() {
        val missing = retrofitDtos.filterNot(::isCovered)
        assertTrue(
            "Missing -keep for Retrofit DTOs: $missing",
            missing.isEmpty()
        )
    }

    @Test
    fun `keep targets exist in main sources`() {
        val missing = (gsonDtos + retrofitDtos).filterNot(::declaredInSource)
        assertTrue(
            "proguard-rules.pro keeps classes that no longer exist (typo or moved): $missing",
            missing.isEmpty()
        )
    }

    @Test
    fun `app package is not kept wholesale`() {
        val broadTargets = keepTargets.filter { target ->
            target == "com.taostudio.tapaccounting.**" ||
                target == "com.taostudio.tapaccounting.*" ||
                target == "com.taostudio.tapaccounting.data.**"
        }
        assertTrue(
            "Do not -keep the whole app package; keep DTOs one by one to preserve obfuscation: $broadTargets",
            broadTargets.isEmpty()
        )
    }
}
