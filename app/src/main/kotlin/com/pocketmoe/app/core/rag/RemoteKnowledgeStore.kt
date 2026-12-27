package com.pocketmoe.app.core.rag

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.pocketmoe.app.core.util.MiniJson
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.security.KeyStore
import java.util.Base64
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * 远程知识库连接与绑定关系的本地存储（应用私有目录，无网络依赖）：
 *
 * - `filesDir/knowledge/remote.json`：`{"version":1,"connectors":[...],"bindings":[...]}`，
 *   不含明文 apiKey（也不含 hasApiKey，读取时按密钥文件推导）；
 * - `filesDir/knowledge/remote-secrets.json`：`{"version":1,"secrets":{"<connectorId>":"<token>"}}`，
 *   token 为 `enc:v1:<base64(iv + AES/GCM 密文)>`；AndroidKeyStore 不可用时降级为
 *   `plain:v1:<base64(明文)>`；读取解密失败时 [getConnector] 的 apiKey 返回 null。
 *
 * 所有公开方法都是 @Synchronized；磁盘与 Keystore 操作可能较慢，调用方应在 IO dispatcher 调用。
 * 读写异常不会抛出：读取失败返回空结果并保留磁盘上的旧文件；写入失败保留内存状态、下次变更时重试。
 * 每个成功的变更（含 reload 后状态发生变化）都会让 [revision] 递增，供检索缓存失效。
 */
class RemoteKnowledgeStore(context: Context) {
    private val appContext: Context = context.applicationContext ?: context
    private val rootDir = File(appContext.filesDir, "knowledge")
    private val configFile = File(rootDir, CONFIG_FILE)
    private val secretsFile = File(rootDir, SECRETS_FILE)

    /** 内存中的连接配置，始终不含明文 apiKey、hasApiKey 为 false（对外返回时再按密钥表推导）。 */
    private val connectors = LinkedHashMap<String, RemoteConnector>()
    private val bindings = LinkedHashMap<String, RemoteBinding>()

    /** connectorId → 密钥 token（enc:v1: 或 plain:v1: 前缀的 base64）。 */
    private val secrets = LinkedHashMap<String, String>()

    @Volatile
    private var revisionCounter: Long = 0L

    /** 每次成功变更 +1；用于检索缓存失效。 */
    val revision: Long get() = revisionCounter

    init {
        runCatching { if (!rootDir.isDirectory) rootDir.mkdirs() }
        loadState(initial = true)
    }

    // ------------------------------------------------------------- connectors

    /** 列出全部连接：apiKey 恒为 null，hasApiKey 表示密钥文件中是否存在该连接的密钥。 */
    @Synchronized
    fun listConnectors(): List<RemoteConnector> =
        connectors.values.map { it.copy(apiKey = null, hasApiKey = secrets.containsKey(it.id)) }

    /** 读取单个连接，含解密后的 apiKey；解密失败时 apiKey 为 null。 */
    @Synchronized
    fun getConnector(id: String): RemoteConnector? {
        val key = id.trim()
        val stored = connectors[key] ?: return null
        val token = secrets[key]
        val apiKey = token?.let { RemoteSecretCipher.decrypt(it) }
        return stored.copy(apiKey = apiKey, hasApiKey = !token.isNullOrEmpty())
    }

    /**
     * 新建或更新连接：
     * - 空 id 自动生成 UUID；
     * - baseUrl 按提供方校验并规范化（GENERIC 保留完整地址，其余去尾斜杠），非法抛 [IllegalArgumentException]；
     * - apiKey == null 保留旧密钥（新建则无密钥）；apiKey 非 null 时替换该连接的密钥，空串 / 全空白表示清除；
     * - 返回带 id 与 hasApiKey 的副本（不含明文 apiKey，需要时用 [getConnector]）。
     */
    @Synchronized
    fun saveConnector(connector: RemoteConnector): RemoteConnector {
        val now = System.currentTimeMillis()
        val id = connector.id.trim().ifEmpty { UUID.randomUUID().toString() }
        val existing = connectors[id]
        val provider = connector.provider
        // 非法 baseUrl 在这里抛 IllegalArgumentException，由调用方展示。
        val baseUrl = RemoteKnowledgeProtocol.normalizeBaseUrl(connector.baseUrl, provider)
        val name = connector.name.trim().ifEmpty { provider.label }
        val createdAt = existing?.createdAt ?: connector.createdAt.takeIf { it > 0L } ?: now
        val requestedKey = connector.apiKey
        var secretsDirty = false
        if (requestedKey != null) {
            val plain = requestedKey.trim()
            if (plain.isEmpty()) {
                if (secrets.remove(id) != null) secretsDirty = true
            } else {
                val token = RemoteSecretCipher.encrypt(plain)
                val previous = secrets.put(id, token)
                if (previous != token) secretsDirty = true
            }
        }
        val stored = RemoteConnector(
            id = id,
            name = name,
            provider = provider,
            baseUrl = baseUrl,
            apiKey = null,
            createdAt = createdAt,
            updatedAt = now,
            hasApiKey = false,
        )
        connectors[id] = stored
        if (secretsDirty) persistSecrets()
        persistConfig()
        revisionCounter++
        return stored.copy(apiKey = null, hasApiKey = secrets.containsKey(id))
    }

    /** 删除连接，同时删除它名下的全部绑定与密钥；仅当连接存在时返回 true。 */
    @Synchronized
    fun deleteConnector(id: String): Boolean {
        val key = id.trim()
        if (!connectors.containsKey(key)) return false
        connectors.remove(key)
        val iterator = bindings.values.iterator()
        while (iterator.hasNext()) {
            if (iterator.next().connectorId == key) iterator.remove()
        }
        val secretRemoved = secrets.remove(key) != null
        if (secretRemoved) persistSecrets()
        persistConfig()
        revisionCounter++
        return true
    }

    // --------------------------------------------------------------- bindings

    /** 列出绑定；baseId 为 null 时返回全部，否则只返回该本地知识库的绑定。 */
    @Synchronized
    fun listBindings(baseId: String? = null): List<RemoteBinding> {
        val filter = baseId?.trim()
        return bindings.values
            .filter { filter == null || it.baseId == filter }
            .map { it.copy() }
    }

    @Synchronized
    fun getBinding(id: String): RemoteBinding? = bindings[id.trim()]?.copy()

    /**
     * 新建或更新绑定：
     * - 空 id 自动生成 UUID；createdAt 保留已有值（新建时取传入值 > 0，否则当前时间）；updatedAt 自动刷新；
     * - 校验 baseId / connectorId 非空、connector 存在、topK 1..20、scoreThreshold 0..1、
     *   weight 0.05..5、timeoutMs 1000..30000，不合法抛 [IllegalArgumentException]；
     * - 返回规范化后的副本。
     */
    @Synchronized
    fun saveBinding(binding: RemoteBinding): RemoteBinding {
        val now = System.currentTimeMillis()
        val id = binding.id.trim().ifEmpty { UUID.randomUUID().toString() }
        val existing = bindings[id]
        val baseId = binding.baseId.trim()
        val connectorId = binding.connectorId.trim()
        require(baseId.isNotEmpty()) { "baseId 不能为空" }
        require(connectorId.isNotEmpty()) { "connectorId 不能为空" }
        require(connectors.containsKey(connectorId)) { "连接器不存在：$connectorId" }
        require(binding.topK in 1..20) { "topK 必须在 1..20 之间" }
        require(binding.scoreThreshold.isFinite() && binding.scoreThreshold in 0.0..1.0) {
            "scoreThreshold 必须在 0..1 之间"
        }
        require(binding.weight.isFinite() && binding.weight in 0.05..5.0) {
            "weight 必须在 0.05..5 之间"
        }
        require(binding.timeoutMs in 1000..30000) { "timeoutMs 必须在 1000..30000 之间" }
        val createdAt = existing?.createdAt ?: binding.createdAt.takeIf { it > 0L } ?: now
        val normalized = binding.copy(
            id = id,
            baseId = baseId,
            connectorId = connectorId,
            remoteBaseId = binding.remoteBaseId.trim(),
            remoteName = binding.remoteName.trim(),
            createdAt = createdAt,
            updatedAt = now,
        )
        bindings[id] = normalized
        persistConfig()
        revisionCounter++
        return normalized.copy()
    }

    @Synchronized
    fun deleteBinding(id: String): Boolean {
        val key = id.trim()
        if (bindings.remove(key) == null) return false
        persistConfig()
        revisionCounter++
        return true
    }

    /** 删除某个本地知识库的全部绑定，返回删除数量。 */
    @Synchronized
    fun deleteBindingsForBase(baseId: String): Int {
        val key = baseId.trim()
        if (key.isEmpty()) return 0
        var removed = 0
        val iterator = bindings.values.iterator()
        while (iterator.hasNext()) {
            if (iterator.next().baseId == key) {
                iterator.remove()
                removed++
            }
        }
        if (removed > 0) {
            persistConfig()
            revisionCounter++
        }
        return removed
    }

    // ---------------------------------------------------------------- backup

    /**
     * 导出不含密钥的配置 JSON（与 remote.json 同构，可用于备份）。序列化失败时返回 null。
     */
    @Synchronized
    fun exportConfig(): String? = try {
        MiniJson.stringify(buildConfigMap())
    } catch (_: Throwable) {
        null
    }

    // ---------------------------------------------------------------- reload

    /**
     * 重新从磁盘读取连接、绑定与密钥。
     * 读取失败时对应数据置空（保留磁盘上的旧文件，不覆盖）；密钥文件读取失败时保留内存中已有的密钥。
     * 重载后的状态与重载前不同则 [revision] +1。
     */
    @Synchronized
    fun reload() {
        loadState(initial = false)
    }

    // ------------------------------------------------------------- internals

    private data class ConfigSnapshot(
        val connectors: List<RemoteConnector>,
        val bindings: List<RemoteBinding>,
    )

    private fun loadState(initial: Boolean) {
        val oldConnectors = connectors.values.toList()
        val oldBindings = bindings.values.toList()
        val oldSecrets = LinkedHashMap(secrets)
        val snapshot = readConfigFromDisk()
        val loadedSecrets = readSecretsFromDisk()
        val newConnectors = LinkedHashMap<String, RemoteConnector>()
        for (connector in snapshot.connectors) newConnectors[connector.id] = connector
        val newBindings = LinkedHashMap<String, RemoteBinding>()
        for (binding in snapshot.bindings) newBindings[binding.id] = binding
        val effectiveSecrets: Map<String, String> = loadedSecrets ?: oldSecrets
        connectors.clear()
        connectors.putAll(newConnectors)
        bindings.clear()
        bindings.putAll(newBindings)
        secrets.clear()
        secrets.putAll(effectiveSecrets)
        if (!initial) {
            val changed = oldConnectors != newConnectors.values.toList() ||
                oldBindings != newBindings.values.toList() ||
                oldSecrets != effectiveSecrets
            if (changed) revisionCounter++
        }
    }

    private fun readConfigFromDisk(): ConfigSnapshot {
        if (!configFile.isFile) return ConfigSnapshot(emptyList(), emptyList())
        return try {
            val root = MiniJson.parse(configFile.readText(Charsets.UTF_8)) as? Map<*, *>
                ?: return ConfigSnapshot(emptyList(), emptyList())
            if (asInt(root["version"]) != CONFIG_VERSION) return ConfigSnapshot(emptyList(), emptyList())
            val rawConnectors = root["connectors"] ?: emptyList<Any?>()
            val rawBindings = root["bindings"] ?: emptyList<Any?>()
            if (rawConnectors !is List<*> || rawBindings !is List<*>) {
                return ConfigSnapshot(emptyList(), emptyList())
            }
            val now = System.currentTimeMillis()
            val loadedConnectors = ArrayList<RemoteConnector>()
            val connectorIds = HashSet<String>()
            for (raw in rawConnectors) {
                val entry = raw as? Map<*, *> ?: continue
                val id = asString(entry["id"])?.trim().orEmpty()
                if (id.isEmpty() || id in connectorIds) continue
                val provider = RemoteProvider.fromId(asString(entry["provider"]))
                val baseUrl = try {
                    RemoteKnowledgeProtocol.normalizeBaseUrl(entry["baseUrl"] as? String ?: "", provider)
                } catch (_: IllegalArgumentException) {
                    continue
                }
                val createdAt = asLong(entry["createdAt"]) ?: now
                loadedConnectors.add(
                    RemoteConnector(
                        id = id,
                        name = asString(entry["name"])?.trim().orEmpty().ifEmpty { provider.label },
                        provider = provider,
                        baseUrl = baseUrl,
                        apiKey = null,
                        createdAt = createdAt,
                        updatedAt = asLong(entry["updatedAt"]) ?: createdAt,
                        hasApiKey = false,
                    ),
                )
                connectorIds.add(id)
            }
            val loadedBindings = ArrayList<RemoteBinding>()
            val bindingIds = HashSet<String>()
            for (raw in rawBindings) {
                val entry = raw as? Map<*, *> ?: continue
                val id = asString(entry["id"])?.trim().orEmpty()
                if (id.isEmpty() || id in bindingIds) continue
                val baseId = asString(entry["baseId"])?.trim().orEmpty()
                val connectorId = asString(entry["connectorId"])?.trim().orEmpty()
                if (baseId.isEmpty() || connectorId.isEmpty() || connectorId !in connectorIds) continue
                val createdAt = asLong(entry["createdAt"]) ?: now
                val rawThreshold = asDouble(entry["scoreThreshold"]) ?: 0.2
                val rawWeight = asDouble(entry["weight"]) ?: 1.0
                loadedBindings.add(
                    RemoteBinding(
                        id = id,
                        baseId = baseId,
                        connectorId = connectorId,
                        remoteBaseId = asString(entry["remoteBaseId"])?.trim().orEmpty(),
                        remoteName = asString(entry["remoteName"])?.trim().orEmpty(),
                        enabled = asString(entry["enabled"])?.toBooleanStrictOrNull() ?: asBool(entry["enabled"]) ?: true,
                        topK = (asInt(entry["topK"]) ?: 6).coerceIn(1, 20),
                        scoreThreshold = if (rawThreshold.isFinite()) rawThreshold.coerceIn(0.0, 1.0) else 0.2,
                        weight = if (rawWeight.isFinite()) rawWeight.coerceIn(0.05, 5.0) else 1.0,
                        timeoutMs = (asInt(entry["timeoutMs"]) ?: 8000).coerceIn(1000, 30000),
                        createdAt = createdAt,
                        updatedAt = asLong(entry["updatedAt"]) ?: createdAt,
                        lastTestAt = asLong(entry["lastTestAt"]),
                        lastTestOk = asBool(entry["lastTestOk"]),
                        lastTestMessage = asString(entry["lastTestMessage"]).orEmpty(),
                    ),
                )
                bindingIds.add(id)
            }
            ConfigSnapshot(loadedConnectors, loadedBindings)
        } catch (_: Throwable) {
            // 读取/解析失败：返回空列表，保留磁盘上的旧文件。
            ConfigSnapshot(emptyList(), emptyList())
        }
    }

    /** 读取密钥文件；文件不存在视为空表；读取/解析失败返回 null（调用方保留内存中的旧密钥）。 */
    private fun readSecretsFromDisk(): LinkedHashMap<String, String>? {
        if (!secretsFile.isFile) return LinkedHashMap()
        return try {
            val root = MiniJson.parse(secretsFile.readText(Charsets.UTF_8)) as? Map<*, *> ?: return null
            if (asInt(root["version"]) != CONFIG_VERSION) return null
            val rawSecrets = root["secrets"] as? Map<*, *> ?: return null
            val result = LinkedHashMap<String, String>()
            for ((rawId, rawToken) in rawSecrets) {
                val id = (rawId as? String)?.trim().orEmpty()
                val token = rawToken as? String ?: continue
                if (id.isNotEmpty() && token.isNotEmpty()) result[id] = token
            }
            result
        } catch (_: Throwable) {
            null
        }
    }

    private fun buildConfigMap(): Map<String, Any?> {
        val connectorList = connectors.values.map { connector ->
            linkedMapOf<String, Any?>(
                "id" to connector.id,
                "name" to connector.name,
                "provider" to connector.provider.id,
                "baseUrl" to connector.baseUrl,
                "createdAt" to connector.createdAt,
                "updatedAt" to connector.updatedAt,
            )
        }
        val bindingList = bindings.values.map { binding ->
            linkedMapOf<String, Any?>(
                "id" to binding.id,
                "baseId" to binding.baseId,
                "connectorId" to binding.connectorId,
                "remoteBaseId" to binding.remoteBaseId,
                "remoteName" to binding.remoteName,
                "enabled" to binding.enabled,
                "topK" to binding.topK,
                "scoreThreshold" to binding.scoreThreshold,
                "weight" to binding.weight,
                "timeoutMs" to binding.timeoutMs,
                "createdAt" to binding.createdAt,
                "updatedAt" to binding.updatedAt,
                "lastTestAt" to binding.lastTestAt,
                "lastTestOk" to binding.lastTestOk,
                "lastTestMessage" to binding.lastTestMessage,
            )
        }
        return linkedMapOf<String, Any?>(
            "version" to CONFIG_VERSION,
            "connectors" to connectorList,
            "bindings" to bindingList,
        )
    }

    private fun persistConfig() {
        try {
            writeAtomically(configFile, MiniJson.stringify(buildConfigMap()))
        } catch (_: Throwable) {
            // 写入失败不崩溃：内存状态继续可用，下次变更时再落盘。
        }
    }

    private fun persistSecrets() {
        try {
            val root = linkedMapOf<String, Any?>(
                "version" to CONFIG_VERSION,
                "secrets" to LinkedHashMap(secrets),
            )
            writeAtomically(secretsFile, MiniJson.stringify(root))
        } catch (_: Throwable) {
            // 写入失败不崩溃。
        }
    }

    /** tmp + rename 原子写入；仅在 rename 不支持覆盖的文件系统上退回「删旧 + 重命名 + 覆盖拷贝」。 */
    private fun writeAtomically(target: File, content: String) {
        val parent = target.parentFile
        if (parent != null && !parent.isDirectory) parent.mkdirs()
        val temp = File(parent, target.name + ".tmp")
        try {
            FileOutputStream(temp).use { out ->
                out.write(content.toByteArray(Charsets.UTF_8))
                out.flush()
                out.fd.sync()
            }
            if (!temp.renameTo(target)) {
                target.delete()
                if (!temp.renameTo(target)) {
                    temp.copyTo(target, overwrite = true)
                    temp.delete()
                }
            }
        } catch (t: Throwable) {
            runCatching { temp.delete() }
            throw t
        }
    }

    private fun asString(value: Any?): String? = value as? String

    private fun asLong(value: Any?): Long? = when (value) {
        is Number -> value.toLong()
        is String -> value.trim().toLongOrNull()
        else -> null
    }

    private fun asInt(value: Any?): Int? = when (value) {
        is Number -> value.toInt()
        is String -> value.trim().toIntOrNull() ?: value.trim().toDoubleOrNull()?.toInt()
        else -> null
    }

    private fun asDouble(value: Any?): Double? = when (value) {
        is Number -> value.toDouble()
        is String -> value.trim().toDoubleOrNull()
        else -> null
    }

    private fun asBool(value: Any?): Boolean? = when (value) {
        is Boolean -> value
        is String -> value.trim().toBooleanStrictOrNull()
        else -> null
    }

    private companion object {
        const val CONFIG_FILE = "remote.json"
        const val SECRETS_FILE = "remote-secrets.json"
        const val CONFIG_VERSION = 1
    }
}

/**
 * 密钥加解密：AndroidKeyStore 中别名 [ALIAS] 的 AES-256/GCM 密钥，密文 token 为
 * `enc:v1:<base64(12 字节 IV + 密文与 16 字节 tag)>`；Keystore 不可用或加解密抛错时，
 * 加密退化为 `plain:v1:<base64(明文)>`、解密返回 null，绝不向调用方抛出异常。
 */
private object RemoteSecretCipher {
    private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    private const val ALIAS = "pocketai_remote_knowledge_keys"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val ENC_PREFIX = "enc:v1:"
    private const val PLAIN_PREFIX = "plain:v1:"
    private const val IV_BYTES = 12
    private const val TAG_BITS = 128

    @Synchronized
    fun encrypt(plain: String): String {
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
            val iv = cipher.iv
            if (iv == null || iv.size != IV_BYTES) {
                throw IllegalStateException("非预期的 GCM IV 长度")
            }
            val encrypted = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
            val combined = ByteArray(iv.size + encrypted.size)
            System.arraycopy(iv, 0, combined, 0, iv.size)
            System.arraycopy(encrypted, 0, combined, iv.size, encrypted.size)
            ENC_PREFIX + Base64.getEncoder().encodeToString(combined)
        } catch (_: Throwable) {
            // Keystore 不可用（无安全硬件、密钥损坏、单元测试环境等）：降级为混淆的明文存储。
            PLAIN_PREFIX + Base64.getEncoder().encodeToString(plain.toByteArray(Charsets.UTF_8))
        }
    }

    @Synchronized
    fun decrypt(token: String): String? {
        return try {
            when {
                token.startsWith(PLAIN_PREFIX) -> {
                    val bytes = Base64.getDecoder().decode(token.substring(PLAIN_PREFIX.length))
                    decodeUtf8Strict(bytes).takeIf { it.isNotEmpty() }
                }
                token.startsWith(ENC_PREFIX) -> {
                    val combined = Base64.getDecoder().decode(token.substring(ENC_PREFIX.length))
                    if (combined.size <= IV_BYTES) return null
                    val cipher = Cipher.getInstance(TRANSFORMATION)
                    cipher.init(
                        Cipher.DECRYPT_MODE,
                        getOrCreateKey(),
                        GCMParameterSpec(TAG_BITS, combined, 0, IV_BYTES),
                    )
                    val decrypted = cipher.doFinal(combined, IV_BYTES, combined.size - IV_BYTES)
                    decodeUtf8Strict(decrypted).takeIf { it.isNotEmpty() }
                }
                else -> null
            }
        } catch (_: Throwable) {
            null
        }
    }

    /** UTF-8 严格解码：非法字节序列直接抛异常（由调用方捕获并返回 null），不产生替换字符。 */
    private fun decodeUtf8Strict(bytes: ByteArray): String =
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString()

    private fun getOrCreateKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = keyStore.getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry
        if (existing != null) return existing.secretKey
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return generator.generateKey()
    }
}
