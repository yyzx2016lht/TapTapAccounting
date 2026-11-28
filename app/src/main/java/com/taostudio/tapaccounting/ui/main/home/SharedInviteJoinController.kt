package com.taostudio.tapaccounting.ui.main.home

import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.textfield.TextInputLayout
import com.taostudio.tapaccounting.BookAccountManager
import com.taostudio.tapaccounting.Prefs
import com.taostudio.tapaccounting.R
import com.taostudio.tapaccounting.data.local.AppDatabase
import com.taostudio.tapaccounting.data.sync.InviteCodec
import com.taostudio.tapaccounting.data.sync.SharedInvite
import com.taostudio.tapaccounting.data.sync.SharedLedgerService
import com.taostudio.tapaccounting.data.sync.SharedOwnershipPolicy
import com.taostudio.tapaccounting.ui.dialog.OverlayDialogs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 共享账本邀请的接收与加入流程：
 * ACTION_SEND 文本、剪贴板识别、手动粘贴、FAJ3 bundle 与旧版邀请、席位认领、合并预检。
 */
internal class SharedInviteJoinController(
    private val activity: AppCompatActivity
) {
    private var pendingInviteDialog = false

    fun handleIntent(source: Intent?) {
        if (source?.action != Intent.ACTION_SEND || source.type != "text/plain") return
        val text = source.getStringExtra(Intent.EXTRA_TEXT).orEmpty()
        source.action = null
        if (InviteCodec.isBundle(text)) {
            val preview = InviteCodec.peekBundle(text) ?: return
            showPendingInviteDialog {
                showBundleInviteConfirmDialog("收到共享账本邀请", preview) {
                    showBundleJoinOptionsDialog(preview, text, "handled_bundle_${preview.ledgerId}_${text.trim().hashCode()}")
                }
            }
            return
        }
        val invite = InviteCodec.decode(text) ?: return
        showPendingInviteDialog {
            showInviteConfirmDialog("收到共享账本邀请", invite) {
                showJoinOptionsDialog(invite, "handled_invite_${invite.ledgerId}_${invite.memberId}")
            }
        }
    }

    fun checkClipboard() {
        if (pendingInviteDialog) return
        val clipboard = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val text = runCatching {
            val clip = clipboard.primaryClip
            if (clip != null && clip.itemCount > 0) {
                clip.getItemAt(0)?.coerceToText(activity)?.toString().orEmpty()
            } else {
                ""
            }
        }.getOrDefault("")
        if (text.isBlank()) return
        if (InviteCodec.isBundle(text)) {
            val preview = InviteCodec.peekBundle(text) ?: return
            val key = "handled_bundle_${preview.ledgerId}_${text.trim().hashCode()}"
            if (isInviteHandled(key)) return
            showPendingInviteDialog {
                showBundleInviteConfirmDialog("发现共享账本邀请", preview) {
                    showBundleJoinOptionsDialog(preview, text, key)
                }
            }
            return
        }
        val invite = InviteCodec.decode(text) ?: return
        val key = "handled_invite_${invite.ledgerId}_${invite.memberId}"
        if (isInviteHandled(key)) return
        showPendingInviteDialog { showInviteConfirmDialog("发现共享账本邀请", invite) { showJoinOptionsDialog(invite, key) } }
    }

    /**
     * 置位 pending 标记并打开邀请弹窗。
     * 构建/加载弹窗本身抛异常时必须复位，否则剪贴板邀请入口会永久锁死。
     */
    private inline fun showPendingInviteDialog(show: () -> Unit) {
        pendingInviteDialog = true
        runCatching(show).onFailure { error ->
            pendingInviteDialog = false
            Toast.makeText(activity, error.message ?: "打开邀请对话框失败", Toast.LENGTH_LONG).show()
        }
    }

    /** 邀请流程协程：任何未捕获异常都要复位 pending 标记并给出提示。 */
    private fun launchPendingInviteTask(block: suspend CoroutineScope.() -> Unit) {
        activity.lifecycleScope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                pendingInviteDialog = false
                Toast.makeText(activity, e.message ?: "加入失败", Toast.LENGTH_LONG).show()
            }
        }
    }

    /** 剪贴板隔离或系统禁止后台读取时的可靠加入入口。 */
    fun showPasteInviteDialog() {
        showJoinInputDialog(
            title = "加入共享账本",
            subtitle = "请粘贴对方发送的完整邀请文本",
            hint = "邀请文本",
            buttonText = "下一步",
            multiline = true
        ) { input, dialog, _ ->
            val raw = input.text.toString()
            if (InviteCodec.isBundle(raw)) {
                val preview = InviteCodec.peekBundle(raw)
                if (preview == null) {
                    input.error = "邀请文本无效或不完整"
                    return@showJoinInputDialog
                }
                dialog.dismiss()
                showPendingInviteDialog {
                    showBundleJoinOptionsDialog(preview, raw, "handled_bundle_${preview.ledgerId}_${preview.joinOrder}")
                }
                return@showJoinInputDialog
            }
            val invite = InviteCodec.decode(raw)
            if (invite == null) {
                input.error = "邀请文本无效或不完整"
                return@showJoinInputDialog
            }
            dialog.dismiss()
            showPendingInviteDialog {
                showJoinOptionsDialog(invite, "handled_invite_${invite.ledgerId}_${invite.memberId}")
            }
        }
    }

    private fun isInviteHandled(key: String): Boolean =
        activity.getSharedPreferences("shared_invites", Context.MODE_PRIVATE).getBoolean(key, false)

    private fun markInviteHandled(key: String) {
        activity.getSharedPreferences("shared_invites", Context.MODE_PRIVATE).edit().putBoolean(key, true).apply()
    }

    /** 复用 dialog_delete_followup_confirm 的通用确认弹窗。 */
    private fun showConfirmDialog(
        title: String,
        message: String,
        confirmText: String,
        widthRatio: Float = 0.86f,
        clearPendingOnDismiss: Boolean = true,
        onCancel: () -> Unit = {},
        onConfirm: () -> Unit
    ) {
        val panel = LayoutInflater.from(activity).inflate(R.layout.dialog_delete_followup_confirm, null, false)
        val dialog = AlertDialog.Builder(ContextThemeWrapper(activity, R.style.Theme_TapAccounting)).setView(panel).create()
        panel.findViewById<TextView>(R.id.tv_followup_confirm_title).text = title
        panel.findViewById<TextView>(R.id.tv_followup_confirm_message).text = message
        panel.findViewById<TextView>(R.id.btn_followup_confirm_cancel).setOnClickListener {
            if (clearPendingOnDismiss) pendingInviteDialog = false
            dialog.dismiss()
            onCancel()
        }
        panel.findViewById<TextView>(R.id.btn_followup_confirm_ok).apply {
            text = confirmText
            setOnClickListener { dialog.dismiss(); onConfirm() }
        }
        dialog.setOnCancelListener {
            if (clearPendingOnDismiss) pendingInviteDialog = false
            onCancel()
        }
        OverlayDialogs.showPageCenterDialog(dialog, activity, widthRatio = widthRatio)
    }

    /** 复用 dialog_book_delete_options 的通用选项列表弹窗。 */
    private fun showOptionListDialog(
        title: String,
        description: String,
        widthRatio: Float = 0.88f,
        clearPendingOnDismiss: Boolean = true,
        onCancel: () -> Unit = {},
        buildOptions: (AlertDialog, LinearLayout) -> Unit
    ) {
        val panel = LayoutInflater.from(activity).inflate(R.layout.dialog_book_delete_options, null, false)
        panel.findViewById<TextView>(R.id.tv_delete_book_title).text = title
        panel.findViewById<TextView>(R.id.tv_delete_book_desc).text = description
        val container = panel.findViewById<LinearLayout>(R.id.layout_delete_book_options)
        val dialog = AlertDialog.Builder(ContextThemeWrapper(activity, R.style.Theme_TapAccounting)).setView(panel).create()
        buildOptions(dialog, container)
        panel.findViewById<TextView>(R.id.btn_delete_book_cancel).setOnClickListener {
            if (clearPendingOnDismiss) pendingInviteDialog = false
            dialog.dismiss()
            onCancel()
        }
        dialog.setOnCancelListener {
            if (clearPendingOnDismiss) pendingInviteDialog = false
            onCancel()
        }
        OverlayDialogs.showPageCenterDialog(dialog, activity, widthRatio = widthRatio)
    }

    private fun addOptionItem(
        container: LinearLayout,
        title: String,
        description: String,
        onClick: () -> Unit
    ) {
        val item = LayoutInflater.from(activity).inflate(R.layout.item_book_delete_option, container, false)
        item.findViewById<TextView>(R.id.tv_delete_option_title).text = title
        item.findViewById<TextView>(R.id.tv_delete_option_desc).text = description
        item.findViewById<TextView>(R.id.tv_delete_option_risk).visibility = View.GONE
        item.setOnClickListener { onClick() }
        container.addView(item)
    }

    private fun showInviteConfirmDialog(title: String, invite: SharedInvite, onJoin: () -> Unit) {
        showConfirmDialog(
            title = title,
            message = "是否加入“${invite.ledgerName}”？",
            confirmText = "加入",
            onConfirm = onJoin
        )
    }

    private fun showJoinInputDialog(
        title: String,
        subtitle: String,
        hint: String,
        buttonText: String,
        multiline: Boolean = false,
        password: Boolean = false,
        initialValue: String? = null,
        onConfirm: (EditText, AlertDialog, TextView) -> Unit
    ) {
        val panel = LayoutInflater.from(activity).inflate(R.layout.dialog_shared_join_input, null, false)
        val input = panel.findViewById<EditText>(R.id.et_shared_join_input).apply {
            this.hint = hint
            if (multiline) {
                minLines = 4
                maxLines = 8
                inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE
            } else if (password) {
                inputType = android.text.InputType.TYPE_CLASS_TEXT
                transformationMethod = android.text.method.PasswordTransformationMethod.getInstance()
                panel.findViewById<TextInputLayout>(R.id.layout_shared_join_input).endIconMode = TextInputLayout.END_ICON_PASSWORD_TOGGLE
            }
            if (!initialValue.isNullOrBlank()) {
                setText(initialValue)
                setSelection(text?.length ?: 0)
            }
        }
        panel.findViewById<TextView>(R.id.tv_shared_join_title).text = title
        panel.findViewById<TextView>(R.id.tv_shared_join_subtitle).text = subtitle
        val dialog = AlertDialog.Builder(ContextThemeWrapper(activity, R.style.Theme_TapAccounting)).setView(panel).create()
        panel.findViewById<TextView>(R.id.btn_shared_join_cancel).setOnClickListener {
            pendingInviteDialog = false
            dialog.dismiss()
        }
        panel.findViewById<TextView>(R.id.btn_shared_join_confirm).apply {
            text = buttonText
            setOnClickListener { onConfirm(input, dialog, this) }
        }
        dialog.setOnCancelListener { pendingInviteDialog = false }
        OverlayDialogs.showPageCenterDialog(
            dialog = dialog,
            ctx = activity,
            widthRatio = 0.88f,
            cancelOnTouchOutside = false
        )
    }

    private fun showBundleInviteConfirmDialog(title: String, preview: InviteCodec.SharedInvitePreview, onJoin: () -> Unit) {
        val pinNote = if (preview.requiresPin) "（需要 6 位口令码）" else "（一键直连，免输密码）"
        showConfirmDialog(
            title = title,
            message = "是否加入“${preview.ledgerName}”？$pinNote",
            confirmText = "加入",
            onConfirm = onJoin
        )
    }

    private suspend fun loadJoinBookOptions(): List<String?> {
        return withContext(Dispatchers.IO) {
            val db = AppDatabase.getDatabase(activity.applicationContext)
            val names = linkedSetOf<String>().apply {
                addAll(BookAccountManager.getBookAccounts(activity))
                addAll(db.billDao().getAllBookNames())
                addAll(db.bookDao().getAll().map { it.name })
            }
            names.filter { name ->
                name.isNotBlank() && name != BookAccountManager.ALL_BOOK &&
                    db.bookDao().getByName(name)?.let { db.sharedLedgerDao().getByBookId(it.id) == null } != false
            }.map { it as String? }
        }
    }

    private fun showBundleJoinOptionsDialog(preview: InviteCodec.SharedInvitePreview, rawText: String, handledKey: String) {
        activity.lifecycleScope.launch {
            val books = runCatching { loadJoinBookOptions().filterNotNull() }
                .getOrElse { error ->
                    pendingInviteDialog = false
                    Toast.makeText(activity, error.message ?: "读取账本列表失败", Toast.LENGTH_LONG).show()
                    return@launch
                }
            if (activity.isFinishing || activity.isDestroyed) {
                pendingInviteDialog = false
                return@launch
            }
            runCatching {
                showOptionListDialog(
                    title = "选择加入方式",
                    description = "可创建新账本，也可将本机已有账本合并进来"
                ) { dialog, container ->
                    val options = listOf(null) + books
                    options.forEach { book ->
                        addOptionItem(
                            container = container,
                            title = book?.let { "合并已有账本“$it”（将自动跳过与云端重复的账单）" } ?: "创建新账本（推荐 · 只拉取云端）",
                            description = if (book == null) "使用“${preview.ledgerName}”创建一个新账本" else "上传其中的普通收支、退款和预算（去重后）"
                        ) {
                            dialog.dismiss()
                            showBundleMemberNameDialog(preview, rawText, handledKey, book)
                        }
                    }
                }
            }.onFailure { error ->
                pendingInviteDialog = false
                Toast.makeText(activity, error.message ?: "打开加入方式失败", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun showBundleMemberNameDialog(preview: InviteCodec.SharedInvitePreview, rawText: String, handledKey: String, existingBookName: String?) {
        showJoinInputDialog(
            title = "设置我的成员名称",
            subtitle = "名称由你自己填写，加入后会显示给共享账本中的其他成员",
            hint = "我的成员名称",
            buttonText = "下一步",
            initialValue = Prefs.getUserChatName(activity).trim().takeUnless { it == "我" }
        ) { input, dialog, _ ->
            val memberName = input.text.toString().trim()
            if (memberName.isBlank()) {
                input.error = "请输入你的成员名称"
                return@showJoinInputDialog
            }
            dialog.dismiss()
            if (preview.requiresPin) {
                showBundlePinDialog(preview, rawText, handledKey, existingBookName, memberName)
            } else {
                executeBundleJoin(rawText, null, handledKey, existingBookName, memberName)
            }
        }
    }

    private fun showBundlePinDialog(preview: InviteCodec.SharedInvitePreview, rawText: String, handledKey: String, existingBookName: String?, memberName: String) {
        showJoinInputDialog("输入 6 位口令码", "创建者设置的 6 位口令码，解包后自动加入", "6 位口令码", "加入", password = true) { input, dialog, button ->
            val pin = input.text.toString().trim()
            if (!Regex("^\\d{4,8}$").matches(pin)) {
                input.error = "口令码必须是 4~8 位数字"
                return@showJoinInputDialog
            }
            val originalText = button.text
            val cancelBtn = dialog.findViewById<TextView>(R.id.btn_shared_join_cancel)
            markSharedSubmitBusy(dialog, button, cancelBtn, "正在加入…")
            activity.lifecycleScope.launch {
                val bundle = runCatching {
                    withContext(Dispatchers.IO) { InviteCodec.decodeBundle(rawText, pin) }
                }.getOrElse { error ->
                    restoreSharedSubmitIdle(activity, dialog, button, cancelBtn, originalText)
                    Toast.makeText(activity, error.message ?: "邀请解析失败", Toast.LENGTH_LONG).show()
                    return@launch
                }
                if (bundle == null) {
                    restoreSharedSubmitIdle(activity, dialog, button, cancelBtn, originalText)
                    Toast.makeText(activity, "口令码错误或邀请已损坏", Toast.LENGTH_LONG).show()
                    return@launch
                }
                dialog.dismiss()
                executeBundleJoin(rawText, pin, handledKey, existingBookName, memberName)
            }
        }
    }

    private fun executeBundleJoin(rawText: String, pin: String?, handledKey: String, existingBookName: String?, memberName: String) {
        launchPendingInviteTask {
            val bundle = withContext(Dispatchers.IO) { InviteCodec.decodeBundle(rawText, pin) }
            if (bundle == null) {
                Toast.makeText(activity, "邀请解析失败", Toast.LENGTH_LONG).show()
                pendingInviteDialog = false
                return@launchPendingInviteTask
            }
            val seatChoice = runCatching {
                resolveJoinSeatChoice(bundle.invite, bundle.webdavPassword)
            }.getOrElse { error ->
                pendingInviteDialog = false
                Toast.makeText(activity, "检查历史成员身份失败：${error.message ?: "请检查网络后重试"}", Toast.LENGTH_LONG).show()
                return@launchPendingInviteTask
            }
            if (!seatChoice.proceed) {
                pendingInviteDialog = false
                return@launchPendingInviteTask
            }
            if (existingBookName != null) {
                // 先跑 previewMerge 弹确认框；预检失败必须中断，绝不盲目合并
                val previewResult = runCatching {
                    withContext(Dispatchers.IO) {
                        SharedLedgerService(activity.applicationContext, AppDatabase.getDatabase(activity.applicationContext))
                            .previewMerge(bundle.invite, bundle.webdavPassword, existingBookName, bundle.ledgerKey)
                    }
                }
                val preview = previewResult.getOrElse { error ->
                    pendingInviteDialog = false
                    Toast.makeText(activity, "合并预检失败：${error.message ?: "请检查网络后重试"}", Toast.LENGTH_LONG).show()
                    return@launchPendingInviteTask
                }
                val proceed = withContext(Dispatchers.Main) {
                    val latch = CompletableDeferred<Boolean>()
                    showConfirmDialog(
                        title = "合并确认",
                        message = "本机 ${preview.localTotalCount} 条，将跳过重复 ${preview.duplicateCount} 条，仅上传独有 ${preview.uniqueToUploadCount} 条",
                        confirmText = "继续加入",
                        clearPendingOnDismiss = false,
                        onCancel = { latch.complete(false) },
                        onConfirm = { latch.complete(true) }
                    )
                    latch.await()
                }
                if (!proceed) {
                    pendingInviteDialog = false
                    return@launchPendingInviteTask
                }
            }
            runCatching {
                withContext(Dispatchers.IO) {
                    SharedLedgerService(activity.applicationContext, AppDatabase.getDatabase(activity.applicationContext))
                        .join(bundle.invite, bundle.webdavPassword, memberName, existingBookName, bundle.ledgerKey, claimMemberId = seatChoice.claimMemberId)
                }
            }.onSuccess { ledgerId ->
                val db = AppDatabase.getDatabase(activity.applicationContext)
                val ledger = withContext(Dispatchers.IO) { db.sharedLedgerDao().getById(ledgerId) }
                val initialSyncError = withContext(Dispatchers.IO) { db.syncStateDao().get(ledgerId)?.lastError }
                val bookName = ledger?.let { withContext(Dispatchers.IO) { db.bookDao().getById(it.bookId)?.name } }
                if (!bookName.isNullOrBlank()) {
                    BookAccountManager.addBookAccount(activity, bookName)
                    BookAccountManager.setSelectedBook(activity, bookName)
                }
                markInviteHandled(handledKey)
                pendingInviteDialog = false
                val message = if (initialSyncError.isNullOrBlank()) "已加入共享账本" else "已加入，但首次同步失败：$initialSyncError。稍后会自动重试"
                Toast.makeText(activity, message, Toast.LENGTH_LONG).show()
                activity.recreate()
            }.onFailure {
                pendingInviteDialog = false
                Toast.makeText(activity, it.message ?: "加入失败", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun showJoinOptionsDialog(invite: SharedInvite, handledKey: String) {
        activity.lifecycleScope.launch {
            val books = runCatching { loadJoinBookOptions().filterNotNull() }
                .getOrElse { error ->
                    pendingInviteDialog = false
                    Toast.makeText(activity, error.message ?: "读取账本列表失败", Toast.LENGTH_LONG).show()
                    return@launch
                }
            if (activity.isFinishing || activity.isDestroyed) {
                pendingInviteDialog = false
                return@launch
            }
            runCatching {
                showOptionListDialog(
                    title = "选择加入方式",
                    description = "可创建新账本，也可将本机已有账本合并进来"
                ) { dialog, container ->
                    val options = listOf(null) + books
                    options.forEach { book ->
                        addOptionItem(
                            container = container,
                            title = book?.let { "合并到已有账本“$it”" } ?: "创建新账本“${invite.ledgerName}”",
                            description = if (book == null) "使用共享账本名称创建一个新账本" else "上传其中的普通收支、退款和预算"
                        ) {
                            dialog.dismiss()
                            showJoinMemberNameDialog(invite, handledKey, book)
                        }
                    }
                }
            }.onFailure { error ->
                pendingInviteDialog = false
                Toast.makeText(activity, error.message ?: "打开加入方式失败", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun showJoinMemberNameDialog(invite: SharedInvite, handledKey: String, existingBookName: String?) {
        showJoinInputDialog(
            title = "设置我的成员名称",
            subtitle = "名称由你自己填写，加入后会显示给共享账本中的其他成员",
            hint = "我的成员名称",
            buttonText = "下一步",
            initialValue = Prefs.getUserChatName(activity).trim().takeUnless { it == "我" }
        ) { input, dialog, _ ->
            val memberName = input.text.toString().trim()
            if (memberName.isBlank()) {
                input.error = "请输入你的成员名称"
                return@showJoinInputDialog
            }
            dialog.dismiss()
            showJoinPasswordDialog(invite, handledKey, existingBookName, memberName)
        }
    }

    private fun showJoinPasswordDialog(
        invite: SharedInvite,
        handledKey: String,
        existingBookName: String?,
        memberName: String
    ) {
        val title = existingBookName?.let { "合并“$it”并加入" } ?: "加入 ${invite.ledgerName}"
        showJoinInputDialog(title, "请输入创建者同一 WebDAV 账号的应用密码", "WebDAV 应用密码", "加入", password = true) { input, dialog, button ->
            val password = input.text.toString()
            if (password.isBlank()) {
                input.error = "请输入应用密码"
                return@showJoinInputDialog
            }
            val originalText = button.text
            val cancelBtn = dialog.findViewById<TextView>(R.id.btn_shared_join_cancel)
            markSharedSubmitBusy(dialog, button, cancelBtn, "正在加入…")
            launchPendingInviteTask {
                val seatChoice = runCatching { resolveJoinSeatChoice(invite, password) }
                    .getOrElse { error ->
                        restoreSharedSubmitIdle(activity, dialog, button, cancelBtn, originalText)
                        Toast.makeText(
                            activity,
                            "检查历史成员身份失败：${error.message ?: "请检查网络后重试"}",
                            Toast.LENGTH_LONG
                        ).show()
                        return@launchPendingInviteTask
                    }
                if (!seatChoice.proceed) {
                    restoreSharedSubmitIdle(activity, dialog, button, cancelBtn, originalText)
                    return@launchPendingInviteTask
                }
                runCatching {
                    withContext(Dispatchers.IO) {
                        SharedLedgerService(activity.applicationContext, AppDatabase.getDatabase(activity.applicationContext))
                            .join(
                                invite, password, memberName, existingBookName,
                                claimMemberId = seatChoice.claimMemberId
                            )
                    }
                }
                    .onSuccess { ledgerId ->
                        val db = AppDatabase.getDatabase(activity.applicationContext)
                        val ledger = withContext(Dispatchers.IO) { db.sharedLedgerDao().getById(ledgerId) }
                        val initialSyncError = withContext(Dispatchers.IO) {
                            db.syncStateDao().get(ledgerId)?.lastError
                        }
                        val bookName = ledger?.let { withContext(Dispatchers.IO) { db.bookDao().getById(it.bookId)?.name } }
                        if (!bookName.isNullOrBlank()) {
                            BookAccountManager.addBookAccount(activity, bookName)
                            BookAccountManager.setSelectedBook(activity, bookName)
                        }
                        markInviteHandled(handledKey)
                        dialog.dismiss(); pendingInviteDialog = false
                        val message = if (initialSyncError.isNullOrBlank()) {
                            "已加入共享账本"
                        } else {
                            "已加入，但首次同步失败：$initialSyncError。稍后会自动重试"
                        }
                        Toast.makeText(activity, message, Toast.LENGTH_LONG).show()
                        activity.recreate()
                    }.onFailure {
                        restoreSharedSubmitIdle(activity, dialog, button, cancelBtn, originalText)
                        Toast.makeText(activity, it.message ?: "加入失败", Toast.LENGTH_LONG).show()
                    }
            }
        }
    }

    private data class JoinSeatChoice(val proceed: Boolean, val claimMemberId: String?)

    /** 结合本机 knownIds 判断是否自动认领历史席位；无法自动匹配时让用户选择。 */
    private suspend fun resolveJoinSeatChoice(invite: SharedInvite, password: String): JoinSeatChoice {
        val resolution = withContext(Dispatchers.IO) {
            SharedLedgerService(activity.applicationContext, AppDatabase.getDatabase(activity.applicationContext))
                .inspectJoinSeats(invite, password)
        }
        val auto = resolution.autoMatchedSeat
        if (auto != null) return JoinSeatChoice(true, auto.memberId)
        if (resolution.claimableSeats.isEmpty()) return JoinSeatChoice(true, null)
        val chosen = showJoinSeatClaimDialog(resolution, invite.memberId)
            ?: return JoinSeatChoice(false, null)
        return JoinSeatChoice(true, chosen)
    }

    private suspend fun showJoinSeatClaimDialog(
        resolution: SharedOwnershipPolicy.JoinSeatResolution,
        inviteMemberId: String
    ): String? = withContext(Dispatchers.Main) {
        val latch = CompletableDeferred<String?>()
        showOptionListDialog(
            title = "认领历史成员身份",
            description = "该共享账本包含保留的历史成员账单；如果你是其中一员请选择认领，否则可作为全新成员加入",
            clearPendingOnDismiss = false,
            onCancel = { latch.complete(null) }
        ) { dialog, container ->
            fun addOption(title: String, description: String, memberId: String) {
                addOptionItem(container, title, description) {
                    dialog.dismiss()
                    latch.complete(memberId)
                }
            }

            resolution.claimableSeats.forEach { seat ->
                addOption(
                    title = "认领「${seat.displayName.ifBlank { "成员${seat.joinOrder}" }}」的历史账单",
                    description = "加入后自动接管该成员此前记录的账单",
                    memberId = seat.memberId
                )
            }
            if (resolution.claimableSeats.none { it.memberId == inviteMemberId }) {
                addOption(
                    title = "作为全新成员加入",
                    description = "保留原历史席位给对方认领，不接管其账单",
                    memberId = inviteMemberId
                )
            }
        }
        latch.await()
    }
}
