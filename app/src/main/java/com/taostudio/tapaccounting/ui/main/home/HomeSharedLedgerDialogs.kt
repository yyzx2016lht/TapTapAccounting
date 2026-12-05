package com.taostudio.tapaccounting.ui.main.home

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.view.LayoutInflater
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.view.ContextThemeWrapper
import androidx.lifecycle.lifecycleScope
import com.taostudio.tapaccounting.BookAccountManager
import com.taostudio.tapaccounting.Prefs
import com.taostudio.tapaccounting.R
import com.taostudio.tapaccounting.data.local.AppDatabase
import com.taostudio.tapaccounting.data.local.entity.SharedLedger
import com.taostudio.tapaccounting.data.local.entity.SharedMember
import com.taostudio.tapaccounting.data.local.entity.SyncState
import com.taostudio.tapaccounting.data.backup.CloudBackupCredentials
import com.taostudio.tapaccounting.data.backup.CloudWebDavPresets
import com.taostudio.tapaccounting.data.sync.InviteCodec
import com.taostudio.tapaccounting.data.sync.SharedLedgerService
import com.taostudio.tapaccounting.data.sync.SharedSyncScheduler
import com.taostudio.tapaccounting.ui.dialog.OverlayDialogs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class SharedDetailSnapshot(
    val ledger: SharedLedger,
    val members: List<SharedMember>,
    val localMember: SharedMember,
    val syncState: SyncState?,
    val pendingCount: Int
)

internal data class SharedDetailAction(
    val title: String,
    val description: String,
    val highRisk: Boolean = false,
    val onClick: () -> Unit
)

/** 二级「成员管理」里的一张卡片；memberId 用来回查 SharedMember，避免把实体塞进纯函数。 */
internal enum class SharedMemberCardKind {
    INVITE_NEW_MEMBER,
    EDIT_MY_NAME,
    INVITE_PENDING_SEAT,
    PENDING_SEAT_ACTIONS,
    REMOVE_JOINED_MEMBER
}

internal data class SharedMemberCard(
    val kind: SharedMemberCardKind,
    val title: String,
    val description: String,
    val highRisk: Boolean = false,
    val memberId: String? = null,
    val joinOrder: Int = 0
)

/** 共享账本弹窗里与 Android 无关的纯文本拼装。 */
internal object HomeSharedLedgerHelpers {
    /** 待加入席位：未加入本地以外的成员；旧数据没有 joinedAt 时用空白昵称兜底判断。 */
    fun isPendingSeat(member: SharedMember): Boolean =
        !member.isLocal &&
            member.joinedAt == null &&
            (member.displayName.isBlank() || !member.profileId.isNullOrBlank())

    fun sharedDetailDescription(snapshot: SharedDetailSnapshot): String {
        val role = if (snapshot.localMember.joinOrder == 1) "创建者" else "成员 ${snapshot.localMember.joinOrder}"
        val members = snapshot.members.sortedBy { it.joinOrder }.joinToString("\n") { member ->
            val reservedPending = isPendingSeat(member) && !member.profileId.isNullOrBlank()
            val name = when {
                reservedPending -> member.resolvedName()
                member.displayName.isBlank() -> "等待加入"
                else -> member.displayName
            }
            val tags = buildList {
                if (member.joinOrder == 1) add("创建者")
                if (member.isLocal) add("我")
                if (reservedPending) add("待认领历史席位")
            }.joinToString(" · ")
            "• $name${if (tags.isBlank()) "" else "（$tags）"}"
        }
        val sync = when {
            snapshot.syncState?.isSyncing == true -> "同步中"
            !snapshot.syncState?.lastError.isNullOrBlank() -> "同步失败：${snapshot.syncState?.lastError}"
            snapshot.syncState?.lastSyncTime ?: 0L > 0L -> {
                val formatted = java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT, java.text.DateFormat.SHORT)
                    .format(java.util.Date(snapshot.syncState?.lastSyncTime ?: 0L))
                "最近同步：$formatted"
            }
            else -> "尚未完成首次同步"
        }
        return buildString {
            append("${SharedLedgerService.webdavProviderLabel(snapshot.ledger.webdavUrl)} · ")
            append(maskSharedAccount(snapshot.ledger.webdavUser))
            append("\n我的身份：$role")
            append("\n成员 ${snapshot.members.size}/${SharedLedger.ACTIVE_MEMBER_LIMIT}\n")
            append(members)
            append("\n$sync · 待上传 ${snapshot.pendingCount} 项")
        }
    }

    fun maskSharedAccount(value: String): String {
        val text = value.trim()
        val at = text.indexOf('@')
        return if (at > 1) "${text.first()}***${text.substring(at)}" else text.take(2) + "***"
    }

    /** 成员管理入口说明：创建者有席位/邀请可管，普通成员只能改自己的名称。 */
    fun memberManageDescription(snapshot: SharedDetailSnapshot, isCreator: Boolean): String {
        val pendingSeats = snapshot.members.count { isPendingSeat(it) }
        return when {
            isCreator && pendingSeats > 0 ->
                "包含 $pendingSeats 个待加入/待认领席位；可邀请、发邀、改名或移除成员"
            isCreator -> "邀请新成员、修改我的昵称或管理已有成员"
            else -> "修改我的成员名称或查看成员列表"
        }
    }

    /**
     * 成员管理卡片的纯数据映射：快捷操作最多 2 张，其余每个成员/席位只占 1 张卡片。
     * 5 个能力（邀请新成员 / 改我的名称 / 发邀 / 撤销邀请 / 移除成员）一个不少。
     */
    fun memberManageCards(snapshot: SharedDetailSnapshot): List<SharedMemberCard> {
        val isCreator = snapshot.localMember.joinOrder == 1
        return buildList {
            if (isCreator && snapshot.members.size < SharedLedger.ACTIVE_MEMBER_LIMIT) {
                add(
                    SharedMemberCard(
                        kind = SharedMemberCardKind.INVITE_NEW_MEMBER,
                        title = "邀请新成员（${snapshot.members.size}/${SharedLedger.ACTIVE_MEMBER_LIMIT}）",
                        description = "创建一个新成员席位；对方加入时自行填写名称"
                    )
                )
            }
            add(
                SharedMemberCard(
                    kind = SharedMemberCardKind.EDIT_MY_NAME,
                    title = "修改我的成员名称",
                    description = "名称由你自己维护，并同步给其他成员"
                )
            )
            if (!isCreator) return@buildList

            snapshot.members
                .sortedBy { it.joinOrder }
                .filter { !it.isLocal }
                .forEach { member ->
                    when {
                        isPendingSeat(member) && !member.profileId.isNullOrBlank() -> add(
                            SharedMemberCard(
                                kind = SharedMemberCardKind.INVITE_PENDING_SEAT,
                                title = "${member.resolvedName()}（待认领历史席位）",
                                description = "保留了原成员历史账单归属 · 点此发送专属邀请",
                                memberId = member.memberId,
                                joinOrder = member.joinOrder
                            )
                        )
                        isPendingSeat(member) -> add(
                            SharedMemberCard(
                                kind = SharedMemberCardKind.PENDING_SEAT_ACTIONS,
                                title = "成员 ${member.joinOrder}（等待加入）",
                                description = "点此发送邀请或撤销该席位",
                                memberId = member.memberId,
                                joinOrder = member.joinOrder
                            )
                        )
                        else -> add(
                            SharedMemberCard(
                                kind = SharedMemberCardKind.REMOVE_JOINED_MEMBER,
                                title = "${member.resolvedName()}（成员 ${member.joinOrder}）",
                                description = "已加入 · 点此管理或移除成员",
                                highRisk = true,
                                memberId = member.memberId,
                                joinOrder = member.joinOrder
                            )
                        )
                    }
                }
        }
    }
}

/** 共享相关提交按钮的统一忙碌态：禁用 + 文案 + 半透明 + 锁对话框，防止误触与重复提交。 */
internal fun markSharedSubmitBusy(
    dialog: AlertDialog,
    confirm: TextView,
    cancel: TextView?,
    busyText: String
): CharSequence {
    val original = confirm.text
    confirm.isEnabled = false
    confirm.alpha = 0.6f
    confirm.text = busyText
    if (cancel != null) {
        cancel.isEnabled = false
        cancel.alpha = 0.6f
    }
    dialog.setCancelable(false)
    dialog.setCanceledOnTouchOutside(false)
    return original
}

internal fun restoreSharedSubmitIdle(
    fragment: androidx.fragment.app.Fragment,
    dialog: AlertDialog?,
    confirm: TextView?,
    cancel: TextView?,
    originalText: CharSequence
) {
    if (!fragment.isAdded) return
    if (dialog != null && !dialog.isShowing) return
    confirm?.apply {
        text = originalText
        isEnabled = true
        alpha = 1f
    }
    cancel?.apply {
        isEnabled = true
        alpha = 1f
    }
    dialog?.setCancelable(true)
    dialog?.setCanceledOnTouchOutside(true)
}

internal fun restoreSharedSubmitIdle(
    activity: AppCompatActivity,
    dialog: AlertDialog?,
    confirm: TextView?,
    cancel: TextView?,
    originalText: CharSequence
) {
    if (activity.isFinishing || activity.isDestroyed) return
    if (dialog != null && !dialog.isShowing) return
    confirm?.apply {
        text = originalText
        isEnabled = true
        alpha = 1f
    }
    cancel?.apply {
        isEnabled = true
        alpha = 1f
    }
    dialog?.setCancelable(true)
    dialog?.setCanceledOnTouchOutside(true)
}

internal fun HomeBookDrawerController.showCreateSharedLedgerDialog(bookName: String) {
    dismissKeyboardForDialog()
    val themeCtx = ContextThemeWrapper(fragment.requireContext(), R.style.Theme_TapAccounting)
    val panel = LayoutInflater.from(fragment.requireContext())
        .inflate(R.layout.dialog_create_shared_ledger, null, false)
    val dialog = AlertDialog.Builder(themeCtx)
        .setView(panel)
        .create()

    val etLedgerName = panel.findViewById<EditText>(R.id.et_shared_ledger_name)
    val etMember1Name = panel.findViewById<EditText>(R.id.et_member1_name)
    val etWebdavUrl = panel.findViewById<EditText>(R.id.et_webdav_url)
    val etWebdavUser = panel.findViewById<EditText>(R.id.et_webdav_user)
    val etWebdavPassword = panel.findViewById<EditText>(R.id.et_webdav_password)

    // 设置默认值
    etLedgerName.setText(bookName)
    etMember1Name.setText(
        Prefs.getUserChatName(fragment.requireContext()).trim().takeUnless { it == "我" }.orEmpty()
    )
    // 若备份页已配置 WebDAV，自动预填；否则默认中科院数据胶囊
    runCatching {
        val ctx = fragment.requireContext()
        val saved = CloudBackupCredentials.loadConfig(ctx)
        if (saved.url.isNotBlank()) etWebdavUrl.setText(saved.url)
        else etWebdavUrl.setText(CloudWebDavPresets.byId("cstcloud")?.defaultUrl.orEmpty())
        if (saved.user.isNotBlank()) etWebdavUser.setText(saved.user)
        if (!saved.password.isNullOrBlank()) etWebdavPassword.setText(saved.password)
    }.onFailure {
        etWebdavUrl.setText(CloudWebDavPresets.byId("cstcloud")?.defaultUrl.orEmpty())
    }
    panel.findViewById<TextView>(R.id.btn_shared_pick_preset).setOnClickListener {
        val ctx = fragment.requireContext()
        val names = CloudWebDavPresets.all.map { it.displayName }.toTypedArray()
        AlertDialog.Builder(ContextThemeWrapper(ctx, R.style.Theme_TapAccounting))
            .setTitle("选择云服务预设")
            .setItems(names) { _, which ->
                etWebdavUrl.setText(CloudWebDavPresets.all[which].defaultUrl)
            }
            .show()
    }
    panel.findViewById<TextView>(R.id.btn_shared_reuse_backup_cloud).setOnClickListener {
        val ctx = fragment.requireContext()
        val saved = CloudBackupCredentials.loadConfig(ctx)
        if (saved.url.isBlank() || saved.user.isBlank()) {
            Toast.makeText(ctx, "备份页尚未配置云同步，请先在备份页填写", Toast.LENGTH_SHORT).show()
            return@setOnClickListener
        }
        etWebdavUrl.setText(saved.url)
        etWebdavUser.setText(saved.user)
        if (!saved.password.isNullOrBlank()) etWebdavPassword.setText(saved.password)
        Toast.makeText(ctx, "已填入备份云配置", Toast.LENGTH_SHORT).show()
    }
        val btnConfirm = panel.findViewById<TextView>(R.id.btn_create_shared_confirm)
        val btnCancel = panel.findViewById<TextView>(R.id.btn_create_shared_cancel)
        btnCancel.setOnClickListener { dialog.dismiss() }
        btnConfirm.setOnClickListener {
            val ledgerName = etLedgerName.text.toString().trim()
            val member1Name = etMember1Name.text.toString().trim()
            val webdavUrl = etWebdavUrl.text.toString().trim()
            val webdavUser = etWebdavUser.text.toString().trim()
            val webdavPassword = etWebdavPassword.text.toString().trim()

            if (ledgerName.isEmpty()) {
                Toast.makeText(fragment.requireContext(), "请输入账本名称", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }

            if (member1Name.isEmpty()) {
                Toast.makeText(fragment.requireContext(), "请输入你的成员名称", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }

            if (webdavUser.isEmpty() || webdavPassword.isEmpty()) {
                Toast.makeText(fragment.requireContext(), "请填写 WebDAV 账号和应用密码", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (webdavUrl.isEmpty()) {
                Toast.makeText(fragment.requireContext(), "请填写 WebDAV 地址", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }

            val originalText = markSharedSubmitBusy(dialog, btnConfirm, btnCancel, "正在云端创建…")
            fragment.lifecycleScope.launch {
                runCatching {
                    withContext(Dispatchers.IO) {
                        SharedLedgerService(fragment.requireContext().applicationContext, AppDatabase.getDatabase(fragment.requireContext()))
                            .create(
                                bookName,
                                ledgerName,
                                member1Name,
                                webdavUrl,
                                webdavUser,
                                webdavPassword
                            )
                    }
                }.onSuccess { ledgerId ->
                    dialog.dismiss()
                    Toast.makeText(fragment.requireContext(), "共享账本已创建，可以继续邀请成员", Toast.LENGTH_LONG).show()
                    showSharedLedgerDetails(bookName, ledgerId)
                }.onFailure { error ->
                    restoreSharedSubmitIdle(fragment, dialog, btnConfirm, btnCancel, originalText)
                    if (fragment.isAdded && dialog.isShowing) {
                        Toast.makeText(fragment.requireContext(), error.message ?: "创建失败", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }

    OverlayDialogs.showPageCenterDialog(
        dialog = dialog,
        ctx = fragment.requireContext(),
        widthRatio = 0.9f,
        cancelOnTouchOutside = false,
        useSolidPanelBackground = true
    )
}

internal fun HomeBookDrawerController.showSharedLedgerAction(bookName: String) {
    fragment.lifecycleScope.launch {
        val result = withContext(Dispatchers.IO) {
            val context = fragment.requireContext().applicationContext
            val db = AppDatabase.getDatabase(context)
            db.bookDao().getByName(bookName)?.let { book ->
                db.sharedLedgerDao().getByBookId(book.id)
            }
        }
        if (result == null) showCreateSharedLedgerDialog(bookName)
        else showSharedLedgerDetails(bookName, result.id)
    }
}

internal fun HomeBookDrawerController.showSharedLedgerDetails(bookName: String, ledgerId: Long) {
    fragment.lifecycleScope.launch {
        val snapshot = withContext(Dispatchers.IO) {
            val db = AppDatabase.getDatabase(fragment.requireContext().applicationContext)
            val ledger = db.sharedLedgerDao().getById(ledgerId) ?: return@withContext null
            val members = db.sharedMemberDao().getByLedgerId(ledgerId)
            val localMember = members.firstOrNull { it.memberId == ledger.localMemberId }
                ?: return@withContext null
            SharedDetailSnapshot(
                ledger = ledger,
                members = members,
                localMember = localMember,
                syncState = db.syncStateDao().get(ledgerId),
                pendingCount = db.syncQueueDao().count(ledgerId)
            )
        } ?: return@launch
        val isCreator = snapshot.localMember.joinOrder == 1

        val panel = LayoutInflater.from(fragment.requireContext())
            .inflate(R.layout.dialog_book_delete_options, null, false)
        panel.findViewById<TextView>(R.id.tv_delete_book_title).text = "共享详情「$bookName」"
        panel.findViewById<TextView>(R.id.tv_delete_book_desc).text =
            HomeSharedLedgerHelpers.sharedDetailDescription(snapshot)
        val container = panel.findViewById<LinearLayout>(R.id.layout_delete_book_options)
        val dialog = AlertDialog.Builder(ContextThemeWrapper(fragment.requireContext(), R.style.Theme_TapAccounting))
            .setView(panel)
            .create()

        val actions = listOf(
            SharedDetailAction(
                title = "立即同步",
                description = "拉取最新账单并上传待同步内容（待上传 ${snapshot.pendingCount} 项）",
                onClick = {
                    SharedSyncScheduler.enqueueFullNow(fragment.requireContext().applicationContext)
                    Toast.makeText(fragment.requireContext(), "已开始同步", Toast.LENGTH_SHORT).show()
                }
            ),
            SharedDetailAction(
                title = "成员管理（${snapshot.members.size}/${SharedLedger.ACTIVE_MEMBER_LIMIT}）",
                description = HomeSharedLedgerHelpers.memberManageDescription(snapshot, isCreator),
                onClick = { showSharedMemberManageDialog(bookName, ledgerId, snapshot) }
            ),
            SharedDetailAction(
                title = "云同步连接设置",
                description = "${SharedLedgerService.webdavProviderLabel(snapshot.ledger.webdavUrl)} · " +
                    "${HomeSharedLedgerHelpers.maskSharedAccount(snapshot.ledger.webdavUser)}；可更新应用密码",
                onClick = { showUpdateSharedPasswordDialog(bookName, ledgerId) }
            ),
            SharedDetailAction(
                title = "退出或解散共享",
                description = if (isCreator) {
                    "可选择保留或删除本地账单退出，或解散整个共享账本"
                } else {
                    "可选择保留全部账单、仅保留我记的账，或删除本地副本"
                },
                highRisk = true,
                onClick = { showExitSharedOptionsDialog(bookName, ledgerId, isCreator) }
            ),
        )

        actions.forEach { action ->
            val item = LayoutInflater.from(fragment.requireContext())
                .inflate(R.layout.item_book_delete_option, container, false)
            item.findViewById<TextView>(R.id.tv_delete_option_title).text = action.title
            item.findViewById<TextView>(R.id.tv_delete_option_desc).text = action.description
            item.findViewById<TextView>(R.id.tv_delete_option_risk).visibility =
                if (action.highRisk) View.VISIBLE else View.GONE
            item.setOnClickListener {
                dialog.dismiss()
                action.onClick()
            }
            container.addView(item)
        }
        panel.findViewById<TextView>(R.id.btn_delete_book_cancel).setOnClickListener { dialog.dismiss() }
        OverlayDialogs.showPageCenterDialog(
            dialog = dialog,
            ctx = fragment.requireContext(),
            widthRatio = 0.86f,
            cancelOnTouchOutside = true,
            useSolidPanelBackground = true
        )
    }
}

/**
 * 二级「成员管理」弹窗：把原来平铺在主详情里的邀请/发邀/改名/移除收敛到这里，
 * 主详情永远只有 4 张卡片。具体操作逻辑与原实现完全一致。
 */
internal fun HomeBookDrawerController.showSharedMemberManageDialog(
    bookName: String,
    ledgerId: Long,
    snapshot: SharedDetailSnapshot
) {
    val isCreator = snapshot.localMember.joinOrder == 1
    val panel = LayoutInflater.from(fragment.requireContext())
        .inflate(R.layout.dialog_book_delete_options, null, false)
    panel.findViewById<TextView>(R.id.tv_delete_book_title).text = "成员管理「$bookName」"
    panel.findViewById<TextView>(R.id.tv_delete_book_desc).text = buildString {
        append("当前成员 ${snapshot.members.size}/${SharedLedger.ACTIVE_MEMBER_LIMIT}；")
        append(
            if (isCreator) "可邀请新成员、发送或撤销邀请、修改我的名称，或移除已加入的成员"
            else "可修改我的成员名称或查看成员列表"
        )
    }
    val container = panel.findViewById<LinearLayout>(R.id.layout_delete_book_options)
    val dialog = AlertDialog.Builder(ContextThemeWrapper(fragment.requireContext(), R.style.Theme_TapAccounting))
        .setView(panel)
        .create()

    val cards = HomeSharedLedgerHelpers.memberManageCards(snapshot)

    cards.forEach { card ->
        val item = LayoutInflater.from(fragment.requireContext())
            .inflate(R.layout.item_book_delete_option, container, false)
        item.findViewById<TextView>(R.id.tv_delete_option_title).text = card.title
        item.findViewById<TextView>(R.id.tv_delete_option_desc).text = card.description
        item.findViewById<TextView>(R.id.tv_delete_option_risk).visibility =
            if (card.highRisk) View.VISIBLE else View.GONE
        item.setOnClickListener {
            dialog.dismiss()
            val member = card.memberId?.let { id -> snapshot.members.firstOrNull { it.memberId == id } }
            when (card.kind) {
                SharedMemberCardKind.INVITE_NEW_MEMBER -> createSharedMemberInvite(ledgerId)
                SharedMemberCardKind.EDIT_MY_NAME ->
                    showEditSharedMemberNameDialog(bookName, ledgerId, snapshot.localMember.displayName)
                SharedMemberCardKind.INVITE_PENDING_SEAT ->
                    card.memberId?.let { copySharedInvite(ledgerId, it) }
                SharedMemberCardKind.PENDING_SEAT_ACTIONS ->
                    member?.let { showPendingSeatActionsDialog(bookName, ledgerId, it) }
                SharedMemberCardKind.REMOVE_JOINED_MEMBER ->
                    member?.let { confirmRemoveSharedMember(bookName, ledgerId, it) }
            }
        }
        container.addView(item)
    }
    panel.findViewById<TextView>(R.id.btn_delete_book_cancel).setOnClickListener { dialog.dismiss() }
    OverlayDialogs.showPageCenterDialog(
        dialog = dialog,
        ctx = fragment.requireContext(),
        widthRatio = 0.86f,
        cancelOnTouchOutside = true,
        useSolidPanelBackground = true
    )
}

/** 待加入席位的二级小菜单：一张卡片管发送，一张卡片管撤销，全部复用现有弹窗样式。 */
internal fun HomeBookDrawerController.showPendingSeatActionsDialog(
    bookName: String,
    ledgerId: Long,
    member: SharedMember
) {
    val panel = LayoutInflater.from(fragment.requireContext())
        .inflate(R.layout.dialog_book_delete_options, null, false)
    panel.findViewById<TextView>(R.id.tv_delete_book_title).text = "成员 ${member.joinOrder}（等待加入）"
    panel.findViewById<TextView>(R.id.tv_delete_book_desc).text = "发送邀请链接，或撤销并释放这个尚未加入的席位"
    val container = panel.findViewById<LinearLayout>(R.id.layout_delete_book_options)
    val dialog = AlertDialog.Builder(ContextThemeWrapper(fragment.requireContext(), R.style.Theme_TapAccounting))
        .setView(panel)
        .create()

    listOf(
        SharedDetailAction(
            title = "发送邀请",
            description = "复制该席位的邀请链接，发给要加入的成员",
            onClick = { copySharedInvite(ledgerId, member.memberId) }
        ),
        SharedDetailAction(
            title = "撤销邀请",
            description = "释放这个尚未加入的成员席位",
            highRisk = true,
            onClick = { confirmCancelSharedInvite(bookName, ledgerId, member) }
        ),
    ).forEach { action ->
        val item = LayoutInflater.from(fragment.requireContext())
            .inflate(R.layout.item_book_delete_option, container, false)
        item.findViewById<TextView>(R.id.tv_delete_option_title).text = action.title
        item.findViewById<TextView>(R.id.tv_delete_option_desc).text = action.description
        item.findViewById<TextView>(R.id.tv_delete_option_risk).visibility =
            if (action.highRisk) View.VISIBLE else View.GONE
        item.setOnClickListener {
            dialog.dismiss()
            action.onClick()
        }
        container.addView(item)
    }
    panel.findViewById<TextView>(R.id.btn_delete_book_cancel).setOnClickListener { dialog.dismiss() }
    OverlayDialogs.showPageCenterDialog(
        dialog = dialog,
        ctx = fragment.requireContext(),
        widthRatio = 0.86f,
        cancelOnTouchOutside = true,
        useSolidPanelBackground = true
    )
}

internal fun HomeBookDrawerController.createSharedMemberInvite(ledgerId: Long) {    fragment.lifecycleScope.launch {
        runCatching {
            withContext(Dispatchers.IO) {
                val ctx = fragment.requireContext().applicationContext
                SharedLedgerService(ctx, AppDatabase.getDatabase(ctx)).createInvite(ledgerId)
            }
        }.onSuccess(::showCreatedInviteDialog).onFailure {
            Toast.makeText(fragment.requireContext(), it.message ?: "创建邀请失败", Toast.LENGTH_LONG).show()
        }
    }
}

internal fun HomeBookDrawerController.copySharedInvite(ledgerId: Long, memberId: String) {
    fragment.lifecycleScope.launch {
        runCatching {
            withContext(Dispatchers.IO) {
                val ctx = fragment.requireContext().applicationContext
                SharedLedgerService(ctx, AppDatabase.getDatabase(ctx)).inviteText(ledgerId, memberId)
            }
        }.onSuccess(::showCreatedInviteDialog).onFailure {
            Toast.makeText(fragment.requireContext(), it.message ?: "读取邀请失败", Toast.LENGTH_LONG).show()
        }
    }
}

internal fun HomeBookDrawerController.confirmCancelSharedInvite(
    bookName: String,
    ledgerId: Long,
    member: SharedMember
) {
    showDeleteFollowupConfirmDialog(
        title = "撤销成员 ${member.joinOrder} 的邀请",
        message = "该邀请链接将失效，并释放一个成员席位。如果对方正在加入，本次操作会检测冲突并停止。",
        confirmText = "撤销邀请",
        isDanger = true
    ) {
        fragment.lifecycleScope.launch {
            val error = withContext(Dispatchers.IO) {
                runCatching {
                    val ctx = fragment.requireContext().applicationContext
                    SharedLedgerService(ctx, AppDatabase.getDatabase(ctx))
                        .cancelInvite(ledgerId, member.memberId)
                }.exceptionOrNull()
            }
            if (error == null) {
                Toast.makeText(fragment.requireContext(), "邀请已撤销", Toast.LENGTH_SHORT).show()
                showSharedLedgerDetails(bookName, ledgerId)
            } else {
                Toast.makeText(fragment.requireContext(), error.message ?: "撤销邀请失败", Toast.LENGTH_LONG).show()
            }
        }
    }
}

internal fun HomeBookDrawerController.showEditSharedMemberNameDialog(
    bookName: String,
    ledgerId: Long,
    currentName: String
) {
    val panel = LayoutInflater.from(fragment.requireContext())
        .inflate(R.layout.dialog_shared_join_input, null, false)
    val input = panel.findViewById<EditText>(R.id.et_shared_join_input).apply {
        hint = "我的成员名称"
        setText(currentName)
        setSelection(text?.length ?: 0)
        inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PERSON_NAME
    }
    panel.findViewById<TextView>(R.id.tv_shared_join_title).text = "修改我的成员名称"
    panel.findViewById<TextView>(R.id.tv_shared_join_subtitle).text = "只修改你自己的名称，并同步给其他成员"
    val dialog = AlertDialog.Builder(ContextThemeWrapper(fragment.requireContext(), R.style.Theme_TapAccounting))
        .setView(panel)
        .create()
    panel.findViewById<TextView>(R.id.btn_shared_join_cancel).setOnClickListener { dialog.dismiss() }
    val btnMemberConfirm = panel.findViewById<TextView>(R.id.btn_shared_join_confirm)
    val btnMemberCancel = panel.findViewById<TextView>(R.id.btn_shared_join_cancel)
    btnMemberConfirm.apply {
        text = "保存"
        setOnClickListener {
            val name = input.text.toString().trim()
            if (name.isBlank()) {
                input.error = "请输入你的成员名称"
                return@setOnClickListener
            }
            val originalText = markSharedSubmitBusy(dialog, btnMemberConfirm, btnMemberCancel, "正在保存…")
            fragment.lifecycleScope.launch {
                val error = withContext(Dispatchers.IO) {
                    runCatching {
                        val ctx = fragment.requireContext().applicationContext
                        SharedLedgerService(ctx, AppDatabase.getDatabase(ctx))
                            .updateLocalMemberName(ledgerId, name)
                    }.exceptionOrNull()
                }
                if (error == null) {
                    dialog.dismiss()
                    Toast.makeText(fragment.requireContext(), "成员名称已更新", Toast.LENGTH_SHORT).show()
                    showSharedLedgerDetails(bookName, ledgerId)
                } else {
                    restoreSharedSubmitIdle(fragment, dialog, btnMemberConfirm, btnMemberCancel, originalText)
                    if (fragment.isAdded && dialog.isShowing) {
                        Toast.makeText(fragment.requireContext(), error.message ?: "更新失败", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }
    OverlayDialogs.showPageCenterDialog(
        dialog = dialog,
        ctx = fragment.requireContext(),
        widthRatio = 0.88f,
        cancelOnTouchOutside = false,
        useSolidPanelBackground = true
    )
}

internal fun HomeBookDrawerController.showUpdateSharedPasswordDialog(bookName: String, ledgerId: Long) {
    val panel = LayoutInflater.from(fragment.requireContext())
        .inflate(R.layout.dialog_shared_join_input, null, false)
    val input = panel.findViewById<EditText>(R.id.et_shared_join_input).apply {
        hint = "WebDAV 应用密码"
        inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
        transformationMethod = android.text.method.PasswordTransformationMethod.getInstance()
    }
    panel.findViewById<TextView>(R.id.tv_shared_join_title).text = "重新连接云同步"
    panel.findViewById<TextView>(R.id.tv_shared_join_subtitle).text = "验证当前账号与共享成员身份后替换本机保存的应用密码"
    val dialog = AlertDialog.Builder(ContextThemeWrapper(fragment.requireContext(), R.style.Theme_TapAccounting))
        .setView(panel)
        .create()
    panel.findViewById<TextView>(R.id.btn_shared_join_cancel).setOnClickListener { dialog.dismiss() }
    val btnPwdConfirm = panel.findViewById<TextView>(R.id.btn_shared_join_confirm)
    val btnPwdCancel = panel.findViewById<TextView>(R.id.btn_shared_join_cancel)
    btnPwdConfirm.apply {
        text = "验证并保存"
        setOnClickListener {
            val password = input.text.toString()
            if (password.isBlank()) {
                input.error = "请输入 WebDAV 应用密码"
                return@setOnClickListener
            }
            val originalText = markSharedSubmitBusy(dialog, btnPwdConfirm, btnPwdCancel, "正在验证并保存…")
            fragment.lifecycleScope.launch {
                val error = withContext(Dispatchers.IO) {
                    runCatching {
                        val ctx = fragment.requireContext().applicationContext
                        SharedLedgerService(ctx, AppDatabase.getDatabase(ctx))
                            .updateJianguoyunPassword(ledgerId, password)
                    }.exceptionOrNull()
                }
                if (error == null) {
                    dialog.dismiss()
                    Toast.makeText(fragment.requireContext(), "云同步连接已更新，正在同步", Toast.LENGTH_LONG).show()
                    showSharedLedgerDetails(bookName, ledgerId)
                } else {
                    restoreSharedSubmitIdle(fragment, dialog, btnPwdConfirm, btnPwdCancel, originalText)
                    if (fragment.isAdded && dialog.isShowing) {
                        Toast.makeText(fragment.requireContext(), error.message ?: "连接验证失败", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }
    OverlayDialogs.showPageCenterDialog(
        dialog = dialog,
        ctx = fragment.requireContext(),
        widthRatio = 0.88f,
        cancelOnTouchOutside = false,
        useSolidPanelBackground = true
    )
}

internal enum class SharedExitMode {
    KEEP_ALL,
    KEEP_LOCAL_ONLY,
    DELETE_ALL
}

internal fun HomeBookDrawerController.showExitSharedOptionsDialog(
    bookName: String,
    ledgerId: Long,
    isCreator: Boolean
) {
    val themeCtx = ContextThemeWrapper(fragment.requireContext(), R.style.Theme_TapAccounting)
    val panel = LayoutInflater.from(fragment.requireContext())
        .inflate(R.layout.dialog_book_delete_options, null, false)
    panel.findViewById<TextView>(R.id.tv_delete_book_title).text = "退出共享账本「$bookName」"
    panel.findViewById<TextView>(R.id.tv_delete_book_desc).text = if (isCreator) {
        "可选择保留或删除本地账单退出，或解散整个共享账本"
    } else {
        "可选择保留全部账单、仅保留我记的账，或删除整个本地副本"
    }
    val container = panel.findViewById<LinearLayout>(R.id.layout_delete_book_options)
    val dialog = AlertDialog.Builder(themeCtx).setView(panel).create()

    fun renderOption(title: String, description: String, highRisk: Boolean, onClick: () -> Unit) {
        val item = LayoutInflater.from(fragment.requireContext())
            .inflate(R.layout.item_book_delete_option, container, false)
        item.findViewById<TextView>(R.id.tv_delete_option_title).text = title
        item.findViewById<TextView>(R.id.tv_delete_option_desc).text = description
        item.findViewById<TextView>(R.id.tv_delete_option_risk).visibility =
            if (highRisk) View.VISIBLE else View.GONE
        item.setOnClickListener {
            dialog.dismiss()
            onClick()
        }
        container.addView(item)
    }

    val options = listOf(
        Triple(
            "保留全部账单",
            "停止同步，保留所有成员账单为本地数据（记住原记账人，以后重开共享可自动认领）",
            SharedExitMode.KEEP_ALL
        ),
        Triple(
            "仅保留我记的账",
            "停止同步，删除其他成员记的账单，只留你自己记的账",
            SharedExitMode.KEEP_LOCAL_ONLY
        ),
        Triple(
            "删除整个本地副本",
            "停止同步，永久删除本机该账本全部账单和预算",
            SharedExitMode.DELETE_ALL
        )
    )
    options.forEach { (title, description, mode) ->
        renderOption(title, description, highRisk = mode != SharedExitMode.KEEP_ALL) {
            confirmExitShared(bookName, ledgerId, mode)
        }
    }
    if (isCreator) {
        renderOption(
            title = "解散共享账本",
            description = "所有成员下次同步后停止共享并保留副本",
            highRisk = true,
        ) {
            confirmDissolveShared(bookName, ledgerId)
        }
    }
    panel.findViewById<TextView>(R.id.btn_delete_book_cancel).setOnClickListener { dialog.dismiss() }
    OverlayDialogs.showPageCenterDialog(
        dialog = dialog,
        ctx = fragment.requireContext(),
        widthRatio = 0.88f,
        cancelOnTouchOutside = true,
        useSolidPanelBackground = true
    )
}

internal fun HomeBookDrawerController.confirmExitShared(
    bookName: String,
    ledgerId: Long,
    mode: SharedExitMode
) {
    val action = when (mode) {
        SharedExitMode.KEEP_ALL -> "退出共享"
        SharedExitMode.KEEP_LOCAL_ONLY -> "退出并只保留我的账"
        SharedExitMode.DELETE_ALL -> "退出并删除"
    }
    val isDanger = mode != SharedExitMode.KEEP_ALL
    fragment.lifecycleScope.launch {
        val pending = withContext(Dispatchers.IO) {
            AppDatabase.getDatabase(fragment.requireContext().applicationContext).syncQueueDao().count(ledgerId)
        }
        val pendingNote = if (pending > 0) "尚未上传的 $pending 项内容将不再上传。" else ""
        val message = when (mode) {
            SharedExitMode.KEEP_ALL ->
                "${pendingNote}将停止同步，“$bookName”当前所有成员账单会保留为本地账本数据，并记住原记账人。"
            SharedExitMode.KEEP_LOCAL_ONLY ->
                "${pendingNote}将停止同步并删除其他成员记的账单，只保留你自己记的账。"
            SharedExitMode.DELETE_ALL ->
                "${pendingNote}将停止同步并永久删除本机“$bookName”的账单和预算；对方及云端数据不受影响。"
        }
        showDeleteFollowupConfirmDialog(action, message, action, isDanger) {
            fragment.lifecycleScope.launch {
                val error = withContext(Dispatchers.IO) {
                    runCatching {
                        val ctx = fragment.requireContext().applicationContext
                        val db = AppDatabase.getDatabase(ctx)
                        when (mode) {
                            SharedExitMode.KEEP_ALL ->
                                SharedLedgerService(ctx, db).exitKeepingLocalCopy(ledgerId)
                            SharedExitMode.KEEP_LOCAL_ONLY ->
                                SharedLedgerService(ctx, db).exitKeepingOnlyLocalBills(ledgerId)
                            SharedExitMode.DELETE_ALL ->
                                SharedLedgerService(ctx, db).exitDeletingLocalCopy(ledgerId)
                        }
                    }.exceptionOrNull()
                }
                if (error != null) {
                    Toast.makeText(fragment.requireContext(), error.message ?: "$action 失败", Toast.LENGTH_LONG).show()
                    return@launch
                }
                if (mode == SharedExitMode.DELETE_ALL) {
                    val fallback = getAvailableBookNames().firstOrNull { it != BookAccountManager.ALL_BOOK && it != bookName }
                    BookAccountManager.removeBookAccount(fragment.requireContext(), bookName, fallback)
                    if (getSelectedBookName() == bookName) setSelectedBookName(fallback ?: BookAccountManager.getDefaultBook(fragment.requireContext()))
                    withContext(Dispatchers.IO) {
                        val ctx = fragment.requireContext().applicationContext
                        cleanupDeletedBookRows(AppDatabase.getDatabase(ctx), bookName)
                    }
                }
                refreshBookAccounts(reloadTransactions = true)
                Toast.makeText(
                    fragment.requireContext(),
                    when (mode) {
                        SharedExitMode.KEEP_ALL -> "已退出共享，全部账单已保留"
                        SharedExitMode.KEEP_LOCAL_ONLY -> "已退出共享，仅保留你记的账"
                        SharedExitMode.DELETE_ALL -> "已退出并删除本地副本"
                    },
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }
}

internal fun HomeBookDrawerController.confirmDissolveShared(bookName: String, ledgerId: Long) {
    showDeleteFollowupConfirmDialog(
        "解散共享账本", "解散后旧邀请失效，所有成员下次同步时都会停止共享并保留本地副本。云端归档不会被直接删除。",
        "确认解散", true
    ) {
        fragment.lifecycleScope.launch {
            val error = withContext(Dispatchers.IO) {
                runCatching {
                    val ctx = fragment.requireContext().applicationContext
                    SharedLedgerService(ctx, AppDatabase.getDatabase(ctx)).dissolve(ledgerId)
                }.exceptionOrNull()
            }
            if (error == null) {
                refreshBookAccounts(reloadTransactions = true)
                Toast.makeText(fragment.requireContext(), "共享账本已解散，本地副本已保留", Toast.LENGTH_LONG).show()
            } else Toast.makeText(fragment.requireContext(), error.message ?: "解散失败", Toast.LENGTH_LONG).show()
        }
    }
}

internal fun HomeBookDrawerController.confirmRemoveSharedMember(
    bookName: String,
    ledgerId: Long,
    member: SharedMember
) {
    showDeleteFollowupConfirmDialog(
        title = "移除成员 ${member.resolvedName()}",
        message = "对方下次同步后将停止共享并保留本地副本，该席位会被释放。确认移除吗？",
        confirmText = "移除成员",
        isDanger = true
    ) {
        fragment.lifecycleScope.launch {
            val error = withContext(Dispatchers.IO) {
                runCatching {
                    val ctx = fragment.requireContext().applicationContext
                    SharedLedgerService(ctx, AppDatabase.getDatabase(ctx))
                        .removeMember(ledgerId, member.memberId)
                }.exceptionOrNull()
            }
            if (error == null) {
                Toast.makeText(fragment.requireContext(), "已移除成员", Toast.LENGTH_SHORT).show()
                showSharedLedgerDetails(bookName, ledgerId)
            } else {
                Toast.makeText(fragment.requireContext(), error.message ?: "移除成员失败", Toast.LENGTH_LONG).show()
            }
        }
    }
}

internal fun HomeBookDrawerController.showCreatedInviteDialog(invite: String, copiedAlready: Boolean = false) {
    val bundlePreview = InviteCodec.peekBundle(invite)
    val legacyDetails = if (bundlePreview == null) InviteCodec.decode(invite) else null
    val ledgerName = bundlePreview?.ledgerName ?: legacyDetails?.ledgerName ?: return
    val memberLabel = bundlePreview?.let {
        if (it.memberName.isBlank()) "新成员席位 ${it.joinOrder}" else it.memberName.ifBlank { "新成员席位 ${it.joinOrder}" }
    } ?: legacyDetails?.memberName?.ifBlank { "新成员席位 ${legacyDetails.joinOrder}" } ?: return
    val providerLabel = runCatching {
        val url = legacyDetails?.webdavUrl
        if (url != null) {
            CloudWebDavPresets.providerLabel(url)
        } else {
            bundlePreview?.webdavHost
                ?.takeIf { it.isNotBlank() }
                ?.let { CloudWebDavPresets.providerLabel(it) }
                ?: "WebDAV 云同步"
        }
    }.getOrDefault("WebDAV 云同步")
    val panel = LayoutInflater.from(fragment.requireContext())
        .inflate(R.layout.dialog_shared_ledger_invite, null, false)
    val dialog = AlertDialog.Builder(fragment.requireContext())
        .setView(panel)
        .create()

    panel.findViewById<TextView>(R.id.tv_shared_invite_subtitle).text =
        if (copiedAlready) "共享账本已创建，邀请已复制到剪贴板"
        else "复制或分享给新成员；对方加入时会自行填写名称"
    panel.findViewById<TextView>(R.id.tv_shared_invite_ledger).text = ledgerName
    panel.findViewById<TextView>(R.id.tv_shared_invite_member).text = memberLabel
    panel.findViewById<TextView>(R.id.tv_shared_invite_provider).text = providerLabel

    panel.findViewById<TextView>(R.id.btn_shared_invite_copy).setOnClickListener {
        val clipboard = fragment.requireContext().getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("敲敲记账 共享账本邀请", invite))
        panel.findViewById<TextView>(R.id.tv_shared_invite_subtitle).text = "邀请已复制到剪贴板"
        Toast.makeText(fragment.requireContext(), "邀请已复制", Toast.LENGTH_SHORT).show()
    }
    panel.findViewById<TextView>(R.id.btn_shared_invite_share).setOnClickListener {
        fragment.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, invite)
        }, "发送共享账本邀请"))
    }
    panel.findViewById<TextView>(R.id.btn_shared_invite_manage).setOnClickListener {
        fragment.lifecycleScope.launch {
            val ledgerUuid = bundlePreview?.ledgerId ?: legacyDetails?.ledgerId ?: return@launch
            val ledger = withContext(Dispatchers.IO) {
                AppDatabase.getDatabase(fragment.requireContext().applicationContext)
                    .sharedLedgerDao().getByUuid(ledgerUuid)
            }
            if (ledger == null) {
                Toast.makeText(fragment.requireContext(), "共享账本不存在", Toast.LENGTH_SHORT).show()
                return@launch
            }
            dialog.dismiss()
            val bookName = withContext(Dispatchers.IO) {
                AppDatabase.getDatabase(fragment.requireContext().applicationContext)
                    .bookDao().getById(ledger.bookId)?.name
            } ?: ledgerName
            showSharedLedgerDetails(bookName, ledger.id)
        }
    }
    panel.findViewById<TextView>(R.id.btn_shared_invite_done).setOnClickListener {
        dialog.dismiss()
    }

    OverlayDialogs.showPageCenterDialog(
        dialog = dialog,
        ctx = fragment.requireContext(),
        widthRatio = 0.88f,
        cancelOnTouchOutside = true,
        useSolidPanelBackground = true
    )
}
