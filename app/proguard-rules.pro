# Add project specific ProGuard rules here.
# You can control the set of applied configuration files using the
# proguardFiles setting in build.gradle.
#
# For more details, see
#   http://developer.android.com/guide/developing/tools/proguard.html

# If your project uses WebView with JS, uncomment the following
# and specify the fully qualified class name to the JavaScript interface
# class:
#-keepclassmembers class fqcn.of.javascript.interface.for.webview {
#   public *;
#}

# Preserve line numbers so release crash stacks point at real source lines.
# Costs only a few KB in the APK and is worth it for field diagnosis.
-keepattributes SourceFile,LineNumberTable

# Uncomment this to hide the original source file name while keeping line
# numbers (stack traces then show "SourceFile:123").
#-renamesourcefileattribute SourceFile

# sherpa-onnx: JNI side may look up classes/methods by original names.
# Keep them to avoid NoClassDefFoundError in release builds.
-keep class com.k2fsa.sherpa.onnx.** { *; }
-keepnames class com.k2fsa.sherpa.onnx.**
-keepclassmembers class com.k2fsa.sherpa.onnx.** {
    native <methods>;
}

# QuickJS（待记规则引擎）：JNI 侧按原始类名/方法名回调，release 不能混淆。
-keep class com.shiqi.quickjs.** { *; }
-keepnames class com.shiqi.quickjs.**
-keepclassmembers class com.shiqi.quickjs.** {
    native <methods>;
}

# Backup/restore uses Gson + TypeToken to deserialize persisted JSON into
# Room entity models. Release builds enable R8, so keep the generic metadata
# that reflection-based parsers rely on to make debug/release behavior match.
#
# Signature is required for Gson TypeToken and Retrofit generic parsing.
# InnerClasses/EnclosingMethod are required so anonymous TypeToken subclasses
# and suspend API signatures can still be reconstructed correctly at runtime.
-keepattributes Signature, InnerClasses, EnclosingMethod
-keepattributes RuntimeVisibleAnnotations, RuntimeVisibleParameterAnnotations, AnnotationDefault
-keepattributes *Annotation*

-keep class com.google.gson.reflect.TypeToken { *; }
-keep class * extends com.google.gson.reflect.TypeToken

# Retrofit suspend APIs parse generic Continuation signatures via reflection.
# If these signatures are stripped in release, Retrofit can crash with:
# "java.lang.Class cannot be cast to java.lang.reflect.ParameterizedType".
-keep class kotlin.coroutines.Continuation
-keep,allowshrinking,allowobfuscation interface * {
    @retrofit2.http.* <methods>;
}
-keepclassmembers,allowshrinking,allowobfuscation interface * {
    @retrofit2.http.* <methods>;
}

-keep class com.taostudio.tapaccounting.data.local.entity.** { *; }

# ---------------------------------------------------------------------------
# Gson 反射 DTO（字段名就是 JSON 契约）
#
# 这些类由 Gson 反射读写字段。R8 若重命名字段/类，debug 全绿、release 却会
# 静默读不到数据（备份丢列、同步分片解析失败、邀请码失效）。
# 只 keep 真正跨 JSON 边界的 DTO，不对 com.taostudio.tapaccounting.** 整体
# 开 -keep，保住混淆与缩包收益。
# ---------------------------------------------------------------------------

# 共享账本同步协议：meta.json / operations/*.json / 预算 payload
# （SharedLedgerService、SharedOperationCodec、SharedBudgetPayloadCodec）
-keep class com.taostudio.tapaccounting.data.sync.protocol.Manifest { *; }
-keep class com.taostudio.tapaccounting.data.sync.protocol.ManifestMember { *; }
-keep class com.taostudio.tapaccounting.data.sync.protocol.Operation { *; }
-keep class com.taostudio.tapaccounting.data.sync.protocol.BudgetPayload { *; }

# 共享账本 V2 分片：成员头 / 月分片 / 预算分片（GZIP 内 JSON）
-keep class com.taostudio.tapaccounting.data.sync.SharedCategoryHint { *; }
-keep class com.taostudio.tapaccounting.data.sync.SharedMemberHead { *; }
-keep class com.taostudio.tapaccounting.data.sync.SharedMonthShard { *; }
-keep class com.taostudio.tapaccounting.data.sync.SharedBudgetRecord { *; }
-keep class com.taostudio.tapaccounting.data.sync.SharedBudgetShard { *; }

# 成员独立账单快照（SharedBillSnapshotCodec）
-keep class com.taostudio.tapaccounting.data.sync.SharedBillSnapshot { *; }

# 旧版邀请码里的 JSON（InviteCodec.decodeLegacy）；FAJ3 bundle 是二进制
# 编解码、不经过 Gson，因此 InviteCodec$SharedInviteBundle 无需 keep。
-keep class com.taostudio.tapaccounting.data.sync.SharedInvite { *; }

# 备份/恢复 DTO：BackupRepository.getFullData → BackupManager(Gson) →
# DataExportManager(TypeToken 反序列化)
-keep class com.taostudio.tapaccounting.data.backup.SharedLedgerBackup { *; }
-keep class com.taostudio.tapaccounting.data.backup.SharedMemberBackup { *; }
-keep class com.taostudio.tapaccounting.data.backup.PendingSyncQueueBackup { *; }
-keep class com.taostudio.tapaccounting.data.backup.PendingSyncOperationBackup { *; }
-keep class com.taostudio.tapaccounting.data.backup.SyncedRemoteFileBackup { *; }
-keep class com.taostudio.tapaccounting.data.backup.SharedRecoverySecret { *; }
-keep class com.taostudio.tapaccounting.data.backup.InvestmentDraftRecordBackup { *; }
-keep class com.taostudio.tapaccounting.data.backup.InvestmentDraftItemBackup { *; }

# Backup V2/V3 内层 manifest 是明文 JSON（信封本身是二进制，无需 keep）
-keep class com.taostudio.tapaccounting.data.backup.BackupV2Manifest { *; }
-keep class com.taostudio.tapaccounting.data.backup.BackupV2Module { *; }

# AI prompt 里直接拼进去的 JSON 片段（buildDataBlock）：字段名进模型上下文，
# 混淆后会退化成 {"a":"e0"}，模型无法把 id 对回真实分类/账本。
-keep class com.taostudio.tapaccounting.PromptCategoryOption { *; }
-keep class com.taostudio.tapaccounting.PromptBookOption { *; }

# Built-in category/asset presets are deserialized from raw JSON with Gson in
# release builds. Keep field names stable so raw data loads exactly like debug.
-keep class com.taostudio.tapaccounting.BuiltInCategory { *; }

# Retrofit/Gson DTOs used by AI config, chat, and model testing.
-keep class com.taostudio.tapaccounting.SiliconFlowApi { *; }
-keep class com.taostudio.tapaccounting.ChatRequest { *; }
-keep class com.taostudio.tapaccounting.Message { *; }
-keep class com.taostudio.tapaccounting.MultimodalMessage { *; }
-keep class com.taostudio.tapaccounting.ContentPart { *; }
-keep class com.taostudio.tapaccounting.ImageUrl { *; }
-keep class com.taostudio.tapaccounting.MessageUnion { *; }
-keep class com.taostudio.tapaccounting.MessageUnion$* { *; }
-keep class com.taostudio.tapaccounting.MessageUnionSerializer { *; }
-keep class com.taostudio.tapaccounting.ResponseFormat { *; }
-keep class com.taostudio.tapaccounting.ChatResponse { *; }
-keep class com.taostudio.tapaccounting.Choice { *; }
-keep class com.taostudio.tapaccounting.AudioResponse { *; }
-keep class com.taostudio.tapaccounting.ModelsResponse { *; }
-keep class com.taostudio.tapaccounting.ModelItem { *; }

# Shizuku screenshot path uses reflection to call Shizuku.newProcess(...).
# R8 may strip/rename reflectively-accessed members in release, causing
# debug works but release returns empty screencap bytes or fails silently.
-keep class rikka.shizuku.Shizuku { *; }
-keep class rikka.shizuku.ShizukuRemoteProcess { *; }
-keep class com.taostudio.tapaccounting.ShizukuHelper { *; }
-keep class com.taostudio.tapaccounting.ShizukuShell { *; }

# TensorFlow Lite
-keep class org.tensorflow.lite.** { *; }
-keepclassmembers class org.tensorflow.lite.** { *; }
-keep class com.taostudio.tapaccounting.tap.** { *; }

# tflite-support 的 TensorAudio 用 AutoValue 生成 Builder，但 auto-value 只是
# 编译期注解处理器、不在运行时类路径上，R8 因此报 "Missing class AutoValue"。
# 仅存在于未调用的辅助类中，属编译期噪音，用 -dontwarn 抑制即可（官方推荐做法）。
-dontwarn com.google.auto.value.AutoValue
-dontwarn com.google.auto.value.AutoValue$Builder

