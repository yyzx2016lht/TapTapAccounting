package com.taostudio.tapaccounting.data.sync

import com.google.gson.Gson
import com.taostudio.tapaccounting.data.sync.protocol.Manifest
import com.taostudio.tapaccounting.data.sync.protocol.Operation
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.util.Base64
import java.util.UUID

data class SharedInvite(
    val ledgerId: String,
    val ledgerName: String,
    val webdavUrl: String,
    val webdavUser: String,
    val remotePath: String,
    val memberId: String,
    val memberName: String,
    val joinOrder: Int,
    val protocolVersion: Int = 1
)

object InviteCodec {
    /** Compact binary invite. Base64url only acts as a copy-safe transport encoding. */
    const val PREFIX = "FAJ2:"
    const val LEGACY_PREFIX = "FlipAccounting-Join:"
    const val BUNDLE_PREFIX = "FAJ3:"
    private const val BUNDLE_VERSION: Byte = 3
    private const val BUNDLE_FLAG_PIN: Byte = 0x01
    private const val BUNDLE_SALT_BYTES = 16
    private const val BUNDLE_NONCE_BYTES = 12
    private const val BUNDLE_PBKDF2_ITERATIONS = 100_000
    private const val MAX_BUNDLE_BYTES = 32 * 1024
    private val BUNDLE_DOMAIN_KEY = "FlipAccounting-FAJ3-v1".toByteArray(Charsets.UTF_8)
    private const val JIANGUOYUN_URL = "https://dav.jianguoyun.com/dav/"
    private const val FLAG_DEFAULT_JIANGUOYUN_URL = 1
    private const val MAX_ENCODED_LENGTH = 8_192
    private val gson = Gson()

    fun encode(invite: SharedInvite): String {
        require(isValid(invite)) { "邀请信息无效" }
        val bytes = ByteArrayOutputStream().also { buffer ->
            DataOutputStream(buffer).use { output ->
                val usesDefaultUrl = invite.webdavUrl == JIANGUOYUN_URL
                output.writeByte(if (usesDefaultUrl) FLAG_DEFAULT_JIANGUOYUN_URL else 0)
                output.writeUuid(invite.ledgerId)
                output.writeUuid(invite.memberId)
                output.writeByte(invite.joinOrder)
                output.writeString(invite.ledgerName)
                output.writeString(invite.webdavUser)
                output.writeString(invite.memberName)
                if (!usesDefaultUrl) output.writeString(invite.webdavUrl)
            }
        }.toByteArray()
        return PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    fun decode(text: String): SharedInvite? {
        val value = text.trim()
        if (value.length > MAX_ENCODED_LENGTH) return null
        return when {
            value.startsWith(PREFIX) -> decodeCompact(value.removePrefix(PREFIX))
            value.startsWith(LEGACY_PREFIX) -> decodeLegacy(value.removePrefix(LEGACY_PREFIX))
            else -> null
        }
    }

    private fun decodeCompact(payload: String): SharedInvite? = runCatching {
        val bytes = Base64.getUrlDecoder().decode(payload)
        DataInputStream(ByteArrayInputStream(bytes)).use { input ->
            val flags = input.readUnsignedByte()
            require(flags and FLAG_DEFAULT_JIANGUOYUN_URL.inv() == 0)
            val ledgerId = input.readUuid()
            val memberId = input.readUuid()
            val joinOrder = input.readUnsignedByte()
            val ledgerName = input.readString()
            val webdavUser = input.readString()
            val memberName = input.readString()
            val webdavUrl = if (flags and FLAG_DEFAULT_JIANGUOYUN_URL != 0) JIANGUOYUN_URL else input.readString()
            require(input.available() == 0)
            SharedInvite(
                ledgerId = ledgerId,
                ledgerName = ledgerName,
                webdavUrl = webdavUrl,
                webdavUser = webdavUser,
                remotePath = "/shared-ledger/$ledgerId",
                memberId = memberId,
                memberName = memberName,
                joinOrder = joinOrder
            ).takeIf(::isValid)
        }
    }.getOrNull()

    private fun decodeLegacy(payload: String): SharedInvite? = runCatching {
        val json = String(Base64.getUrlDecoder().decode(payload), Charsets.UTF_8)
        gson.fromJson(json, SharedInvite::class.java).takeIf(::isValid)
    }.getOrNull()

    private fun isValid(invite: SharedInvite): Boolean =
        invite.protocolVersion == 1 &&
            Operation.UUID_PATTERN.matches(invite.ledgerId) &&
            Operation.UUID_PATTERN.matches(invite.memberId) &&
            invite.joinOrder in 2..Manifest.MAX_MEMBER_COUNT &&
            invite.ledgerName.isNotBlank() && invite.ledgerName.length <= 100 &&
            invite.webdavUrl.isNotBlank() && invite.webdavUrl.length <= 2048 &&
            invite.webdavUser.isNotBlank() && invite.webdavUser.length <= 320 &&
            invite.remotePath == "/shared-ledger/${invite.ledgerId}" &&
            invite.memberName.length <= 40

    private fun DataOutputStream.writeUuid(value: String) {
        UUID.fromString(value).also {
            writeLong(it.mostSignificantBits)
            writeLong(it.leastSignificantBits)
        }
    }

    private fun DataInputStream.readUuid(): String = UUID(readLong(), readLong()).toString()

    private fun DataOutputStream.writeString(value: String) {
        val bytes = value.toByteArray(Charsets.UTF_8)
        require(bytes.size <= 65_535)
        writeShort(bytes.size)
        write(bytes)
    }

    private fun DataInputStream.readString(): String {
        val size = readUnsignedShort()
        require(size <= available())
        return String(ByteArray(size).also(::readFully), Charsets.UTF_8)
    }

    // ---------- FAJ3 一键零配置邀请（含密码与账本密钥，可选 PIN） ----------

    data class SharedInviteBundle(
        val invite: SharedInvite,
        val webdavPassword: String,
        val ledgerKey: ByteArray? = null
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is SharedInviteBundle) return false
            return invite == other.invite &&
                webdavPassword == other.webdavPassword &&
                ((ledgerKey == null && other.ledgerKey == null) ||
                    (ledgerKey != null && other.ledgerKey != null && ledgerKey.contentEquals(other.ledgerKey)))
        }

        override fun hashCode(): Int {
            var result = invite.hashCode()
            result = 31 * result + webdavPassword.hashCode()
            result = 31 * result + (ledgerKey?.let { java.util.Arrays.hashCode(it) } ?: 0)
            return result
        }
    }

    data class SharedInvitePreview(
        val ledgerId: String,
        val ledgerName: String,
        val webdavHost: String,
        val memberName: String,
        val joinOrder: Int,
        val requiresPin: Boolean
    )

    fun isBundle(text: String): Boolean = text.trim().startsWith(BUNDLE_PREFIX)

    fun peekBundle(text: String): SharedInvitePreview? = runCatching {
        val raw = text.trim().removePrefix(BUNDLE_PREFIX)
        require(raw.isNotBlank())
        val bytes = Base64.getUrlDecoder().decode(raw)
        require(bytes.size <= MAX_BUNDLE_BYTES)
        DataInputStream(ByteArrayInputStream(bytes)).use { input ->
            val version = input.readByte()
            require(version == BUNDLE_VERSION)
            val flags = input.readByte()
            val requiresPin = (flags.toInt() and BUNDLE_FLAG_PIN.toInt()) != 0
            val ledgerId = input.readUuid()
            val joinOrder = input.readUnsignedByte()
            val ledgerName = input.readString()
            val webdavHost = input.readString()
            val memberName = input.readString()
            val salt = ByteArray(BUNDLE_SALT_BYTES).also(input::readFully)
            val nonce = ByteArray(BUNDLE_NONCE_BYTES).also(input::readFully)
            require(salt.size == BUNDLE_SALT_BYTES && nonce.size == BUNDLE_NONCE_BYTES)
            require(input.available() > 0)
            SharedInvitePreview(ledgerId, ledgerName, webdavHost, memberName, joinOrder, requiresPin)
        }
    }.getOrNull()

    fun encodeBundle(bundle: SharedInviteBundle, pin: String? = null, random: java.security.SecureRandom = java.security.SecureRandom()): String {
        require(isValid(bundle.invite)) { "邀请信息无效" }
        require(bundle.webdavPassword.isNotBlank() && bundle.webdavPassword.length <= 4096) { "应用密码无效" }
        bundle.ledgerKey?.let { require(it.size == SharedLedgerCrypto.KEY_BYTES) { "账本密钥长度无效" } }
        val requiresPin = !pin.isNullOrBlank()
        if (requiresPin) require(Regex("^\\d{4,8}$").matches(pin!!.trim())) { "口令码必须是 4~8 位数字" }
        val salt = ByteArray(BUNDLE_SALT_BYTES).also(random::nextBytes)
        val nonce = ByteArray(BUNDLE_NONCE_BYTES).also(random::nextBytes)
        val key = deriveBundleKey(pin?.trim(), salt, requiresPin)
        // 明文预览头（同时作为 AAD）
        val header = ByteArrayOutputStream().also { buffer ->
            DataOutputStream(buffer).use { out ->
                out.writeByte(BUNDLE_VERSION.toInt())
                out.writeByte(if (requiresPin) BUNDLE_FLAG_PIN.toInt() else 0)
                out.writeUuid(bundle.invite.ledgerId)
                out.writeByte(bundle.invite.joinOrder)
                out.writeString(bundle.invite.ledgerName)
                out.writeString(hostOf(bundle.invite.webdavUrl))
                out.writeString(bundle.invite.memberName)
                out.write(salt)
                out.write(nonce)
            }
        }.toByteArray()
        val body = ByteArrayOutputStream().also { buffer ->
            DataOutputStream(buffer).use { out ->
                out.writeString(bundle.invite.webdavUrl)
                out.writeString(bundle.invite.webdavUser)
                out.writeString(bundle.invite.remotePath)
                out.writeUuid(bundle.invite.memberId)
                out.writeString(bundle.webdavPassword)
                val ledgerKey = bundle.ledgerKey
                out.writeByte(if (ledgerKey != null) 1 else 0)
                if (ledgerKey != null) out.write(ledgerKey)
            }
        }.toByteArray()
        val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            javax.crypto.Cipher.ENCRYPT_MODE,
            javax.crypto.spec.SecretKeySpec(key, "AES"),
            javax.crypto.spec.GCMParameterSpec(128, nonce)
        )
        cipher.updateAAD(header)
        val encrypted = cipher.doFinal(body)
        return BUNDLE_PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(header + encrypted)
    }

    fun decodeBundle(text: String, pin: String? = null): SharedInviteBundle? = runCatching {
        val raw = text.trim().removePrefix(BUNDLE_PREFIX)
        val bytes = Base64.getUrlDecoder().decode(raw)
        require(bytes.size <= MAX_BUNDLE_BYTES)
        // 先解析头部长度：按顺序读取以确定 header 长度
        val headerEnd = measureBundleHeader(bytes) ?: return null
        val header = bytes.copyOfRange(0, headerEnd)
        val encrypted = bytes.copyOfRange(headerEnd, bytes.size)
        var headerInfo: Triple<String, Int, Boolean>? = null
        var salt = ByteArray(0)
        var nonce = ByteArray(0)
        DataInputStream(ByteArrayInputStream(header)).use { input ->
            require(input.readByte() == BUNDLE_VERSION)
            val flags = input.readByte()
            val requiresPin = (flags.toInt() and BUNDLE_FLAG_PIN.toInt()) != 0
            val ledgerId = input.readUuid()
            val joinOrder = input.readUnsignedByte()
            val ledgerName = input.readString()
            val webdavHost = input.readString()
            val memberName = input.readString()
            salt = ByteArray(BUNDLE_SALT_BYTES).also(input::readFully)
            nonce = ByteArray(BUNDLE_NONCE_BYTES).also(input::readFully)
            require(input.available() == 0)
            headerInfo = Triple(ledgerId, joinOrder, requiresPin)
        }
        val (ledgerId, joinOrder, requiresPin) = headerInfo ?: return null
        // 密钥派生
        val effectivePin = if (requiresPin) {
            val p = pin?.trim()
            if (p.isNullOrEmpty()) return null
            if (!Regex("^\\d{4,8}$").matches(p)) return null
            p
        } else null
        // 无 PIN 包：传入了 PIN 也允许（忽略），有 PIN 包：必须正确
        val key = deriveBundleKey(effectivePin, salt, requiresPin)
        val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            javax.crypto.Cipher.DECRYPT_MODE,
            javax.crypto.spec.SecretKeySpec(key, "AES"),
            javax.crypto.spec.GCMParameterSpec(128, nonce)
        )
        cipher.updateAAD(header)
        val body = try {
            cipher.doFinal(encrypted)
        } catch (e: Exception) {
            return null
        }
        DataInputStream(ByteArrayInputStream(body)).use { input ->
            val webdavUrl = input.readString()
            val webdavUser = input.readString()
            val remotePath = input.readString()
            val memberId = input.readUuid()
            val webdavPassword = input.readString()
            val hasKey = input.readUnsignedByte()
            require(hasKey == 0 || hasKey == 1)
            val ledgerKey = if (hasKey == 1) {
                val k = ByteArray(SharedLedgerCrypto.KEY_BYTES).also(input::readFully)
                k
            } else null
            require(input.available() == 0)
            // 重新读 header 中的预览字段
            DataInputStream(ByteArrayInputStream(header)).use { h ->
                h.readByte(); h.readByte(); h.readUuid(); h.readUnsignedByte()
                val ledgerName = h.readString()
                h.readString()
                val memberName = h.readString()
                val invite = SharedInvite(
                    ledgerId = ledgerId,
                    ledgerName = ledgerName,
                    webdavUrl = webdavUrl,
                    webdavUser = webdavUser,
                    remotePath = remotePath,
                    memberId = memberId,
                    memberName = memberName,
                    joinOrder = joinOrder
                )
                if (!isValid(invite) || webdavPassword.isBlank()) return null
                SharedInviteBundle(invite, webdavPassword, ledgerKey)
            }
        }
    }.getOrNull()

    private fun measureBundleHeader(bytes: ByteArray): Int? = runCatching {
        DataInputStream(ByteArrayInputStream(bytes)).use { input ->
            val startAvailable = input.available()
            input.readByte()
            input.readByte()
            input.readUuid()
            input.readUnsignedByte()
            input.readString()
            input.readString()
            input.readString()
            ByteArray(BUNDLE_SALT_BYTES).also(input::readFully)
            ByteArray(BUNDLE_NONCE_BYTES).also(input::readFully)
            startAvailable - input.available()
        }
    }.getOrNull()

    private fun deriveBundleKey(pin: String?, salt: ByteArray, requiresPin: Boolean): ByteArray {
        return if (requiresPin) {
            pbkdf2HmacSha256(pin!!.toByteArray(Charsets.UTF_8), salt, BUNDLE_PBKDF2_ITERATIONS)
        } else {
            val mac = javax.crypto.Mac.getInstance("HmacSHA256")
            mac.init(javax.crypto.spec.SecretKeySpec(BUNDLE_DOMAIN_KEY, "HmacSHA256"))
            mac.update(salt)
            val out = mac.doFinal("ledger-key-v1".toByteArray(Charsets.UTF_8))
            require(out.size == 32) { "密钥派生失败" }
            out
        }
    }

    private fun pbkdf2HmacSha256(password: ByteArray, salt: ByteArray, iterations: Int): ByteArray {
        val mac = javax.crypto.Mac.getInstance("HmacSHA256")
        mac.init(javax.crypto.spec.SecretKeySpec(password, "HmacSHA256"))
        val block = salt.copyOf(salt.size + 4).apply { this[size - 1] = 1 }
        var u = mac.doFinal(block)
        val result = u.copyOf()
        var prev = u
        val tmp = ByteArray(mac.macLength)
        for (round in 1 until iterations) {
            mac.update(prev)
            mac.doFinal(tmp, 0)
            for (i in result.indices) result[i] = (result[i].toInt() xor tmp[i].toInt()).toByte()
            val swap = prev
            prev = tmp.copyOf()
            tmp.fill(0)
            swap.fill(0)
        }
        return result
    }

    private fun hostOf(url: String): String = runCatching {
        val uri = java.net.URI(url.trim())
        uri.host?.takeIf { it.isNotBlank() } ?: url.trim()
    }.getOrDefault(url.trim())
    }
