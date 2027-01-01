package com.kgs.notes

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.kgs.notes.engine.SourceId
import com.kgs.notes.nextcloud.NextcloudCredentials
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.Writer
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.KeyStore
import java.security.MessageDigest
import java.util.Locale
import java.util.Properties
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.extension
import kotlin.io.path.nameWithoutExtension

data class NextcloudAccountProfile(
    val id: SourceId,
    val name: String,
)

data class ConnectedNextcloudAccount(
    val profile: NextcloudAccountProfile,
    val credentials: NextcloudCredentials,
)

internal interface SecretBox {
    fun seal(plainText: ByteArray, associatedData: ByteArray): ByteArray
    fun open(sealed: ByteArray, associatedData: ByteArray): ByteArray
    fun needsReSeal(sealed: ByteArray): Boolean = false
}

internal class NextcloudAccountStore(
    private val root: Path,
    private val secretBox: SecretBox,
) {
    constructor(root: Path) : this(root, AndroidKeystoreSecretBox())

    private val profilesRoot = root.resolve("profiles")
    private val secretsRoot = root.resolve("secrets")
    private val storeLock = Any()

    fun save(name: String, credentials: NextcloudCredentials): ConnectedNextcloudAccount = synchronized(storeLock) {
        val profile = profileFor(name, credentials)
        val plainText = ZeroingByteArrayOutputStream(512).use { bytes ->
            val output = DataOutputStream(bytes)
            output.writeInt(SECRET_FORMAT_VERSION)
            output.writeUTF(credentials.serverUrl)
            output.writeUTF(credentials.loginName)
            output.writeUTF(credentials.appPassword)
            output.flush()
            bytes.toByteArray()
        }
        val secret = try {
            secretBox.seal(plainText, associatedDataFor(profile.id))
        } finally {
            plainText.fill(0)
        }
        val properties = Properties().apply {
            setProperty("schema", PROFILE_SCHEMA.toString())
            setProperty("id", profile.id.value)
            setProperty("name", profile.name)
        }
        writeBytesAtomically(secretPath(profile.id), secret)
        writePropertiesAtomically(profilePath(profile.id), properties)
        ConnectedNextcloudAccount(profile, credentials)
    }

    fun profileFor(name: String, credentials: NextcloudCredentials) = NextcloudAccountProfile(
        id = stableSourceId(credentials),
        name = normalizeSourceName(name),
    )

    fun load(id: SourceId): ConnectedNextcloudAccount? = synchronized(storeLock) {
        if (!SAFE_SOURCE_ID.matches(id.value)) return@synchronized null
        val path = profilePath(id)
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) return@synchronized null
        runCatching { load(path) }.getOrNull()
    }

    fun loadAll(): List<ConnectedNextcloudAccount> = synchronized(storeLock) {
        if (!Files.isDirectory(profilesRoot)) return@synchronized emptyList()
        Files.list(profilesRoot).use { paths ->
            paths.iterator().asSequence()
                .filter { Files.isRegularFile(it, LinkOption.NOFOLLOW_LINKS) && it.extension == "properties" }
                .mapNotNull { profilePath -> runCatching { load(profilePath) }.getOrNull() }
                .toList()
                .sortedBy { it.profile.name.lowercase(Locale.ROOT) }
        }
    }

    fun remove(id: SourceId): Unit = synchronized(storeLock) {
        profilePath(id).deleteIfExists()
        secretPath(id).deleteIfExists()
    }

    fun rename(id: SourceId, name: String): NextcloudAccountProfile = synchronized(storeLock) {
        val existing = load(id)
            ?: throw IllegalArgumentException("Source is no longer connected")
        val profile = existing.profile.copy(name = normalizeSourceName(name))
        val duplicate = if (Files.isDirectory(profilesRoot)) {
            Files.list(profilesRoot).use { paths ->
                paths.iterator().asSequence()
                    .filter { Files.isRegularFile(it, LinkOption.NOFOLLOW_LINKS) && it.extension == "properties" }
                    .mapNotNull { profilePath -> runCatching { loadProfileMetadata(profilePath) }.getOrNull() }
                    .any { other ->
                        other.id != id &&
                            Files.isRegularFile(secretPath(other.id), LinkOption.NOFOLLOW_LINKS) &&
                            other.name.equals(profile.name, ignoreCase = true)
                    }
            }
        } else {
            false
        }
        require(!duplicate) { "Source names must be unique" }
        val properties = Properties().apply {
            setProperty("schema", PROFILE_SCHEMA.toString())
            setProperty("id", id.value)
            setProperty("name", profile.name)
        }
        writePropertiesAtomically(profilePath(id), properties)
        profile
    }

    private fun loadProfileMetadata(path: Path): NextcloudAccountProfile {
        require(Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
        require(Files.size(path) <= MAX_PROFILE_BYTES)
        val expectedParent = profilesRoot.toAbsolutePath().normalize()
        require(path.toAbsolutePath().normalize().parent == expectedParent)
        val properties = Properties()
        Files.newBufferedReader(path, Charsets.UTF_8).use(properties::load)
        require(properties.getProperty("schema") == PROFILE_SCHEMA.toString())
        val expectedId = path.nameWithoutExtension
        val rawId = properties.getProperty("id") ?: expectedId
        require(rawId == expectedId)
        val id = SourceId(rawId)
        validateSourceId(id)
        return NextcloudAccountProfile(
            id = id,
            name = normalizeSourceName(properties.getProperty("name", "Nextcloud")),
        )
    }

    private fun load(path: Path): ConnectedNextcloudAccount {
        val profile = loadProfileMetadata(path)
        val secretFile = secretPath(profile.id)
        require(Files.isRegularFile(secretFile, LinkOption.NOFOLLOW_LINKS))
        require(Files.size(secretFile) <= MAX_SECRET_FILE_BYTES)
        val sealedBytes = Files.readAllBytes(secretFile)
        val associatedData = associatedDataFor(profile.id)
        val plainText = secretBox.open(sealedBytes, associatedData)
        try {
            val credentials = DataInputStream(ByteArrayInputStream(plainText)).use { input ->
                require(input.readInt() == SECRET_FORMAT_VERSION)
                val loaded = NextcloudCredentials(
                    serverUrl = input.readUTF(),
                    loginName = input.readUTF(),
                    appPassword = input.readUTF(),
                )
                require(input.read() == -1)
                loaded
            }
            require(stableSourceId(credentials) == profile.id)
            if (secretBox.needsReSeal(sealedBytes)) {
                runCatching {
                    val reSealed = secretBox.seal(plainText, associatedData)
                    writeBytesAtomically(secretFile, reSealed)
                }
            }
            return ConnectedNextcloudAccount(profile = profile, credentials = credentials)
        } finally {
            plainText.fill(0)
        }
    }

    private fun validateSourceId(id: SourceId) {
        require(SAFE_SOURCE_ID.matches(id.value)) { "Invalid source identifier" }
    }

    private fun profilePath(id: SourceId): Path {
        validateSourceId(id)
        val expectedParent = profilesRoot.toAbsolutePath().normalize()
        val resolved = expectedParent.resolve("${id.value}.properties").normalize()
        require(resolved.parent == expectedParent) { "Invalid profile path" }
        return resolved
    }

    private fun secretPath(id: SourceId): Path {
        validateSourceId(id)
        val expectedParent = secretsRoot.toAbsolutePath().normalize()
        val resolved = expectedParent.resolve("${id.value}.bin").normalize()
        require(resolved.parent == expectedParent) { "Invalid secret path" }
        return resolved
    }

    private fun associatedDataFor(id: SourceId): ByteArray =
        "kgs-notes-account-secret:${id.value}".toByteArray(Charsets.UTF_8)

    private fun writePropertiesAtomically(path: Path, properties: Properties) {
        path.parent.createDirectories()
        val temporary = Files.createTempFile(path.parent, ".${path.fileName}.", ".tmp")
        try {
            Files.newBufferedWriter(
                temporary,
                Charsets.UTF_8,
                StandardOpenOption.TRUNCATE_EXISTING,
                StandardOpenOption.WRITE,
            ).use { writer: Writer -> properties.store(writer, null) }
            moveAtomically(temporary, path)
        } finally {
            temporary.deleteIfExists()
        }
    }

    private fun writeBytesAtomically(path: Path, bytes: ByteArray) {
        path.parent.createDirectories()
        val temporary = Files.createTempFile(path.parent, ".${path.fileName}.", ".tmp")
        try {
            Files.write(temporary, bytes, StandardOpenOption.TRUNCATE_EXISTING)
            moveAtomically(temporary, path)
        } finally {
            temporary.deleteIfExists()
        }
    }

    private fun moveAtomically(from: Path, to: Path) {
        try {
            Files.move(from, to, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private companion object {
        const val PROFILE_SCHEMA = 1
        const val SECRET_FORMAT_VERSION = 1
        const val MAX_SOURCE_NAME_CODE_POINTS = 48
        const val MAX_PROFILE_BYTES = 16_384L
        const val MAX_SECRET_FILE_BYTES = 1_048_640L
        val SAFE_SOURCE_ID = Regex("^[A-Za-z0-9][A-Za-z0-9_-]{0,63}$")

        fun stableSourceId(credentials: NextcloudCredentials): SourceId {
            val identity = "${credentials.serverUrl.trimEnd('/')}\n${credentials.loginName}"
            val digest = MessageDigest.getInstance("SHA-256").digest(identity.toByteArray(Charsets.UTF_8))
            return SourceId("nextcloud-" + digest.take(12).joinToString("") { "%02x".format(Locale.ROOT, it) })
        }

        fun normalizeSourceName(value: String): String {
            val clean = value.lineSequence().firstOrNull().orEmpty().trim().ifBlank { "Nextcloud" }
            val points = clean.codePoints().toArray()
            return if (points.size <= MAX_SOURCE_NAME_CODE_POINTS) clean else {
                String(points, 0, MAX_SOURCE_NAME_CODE_POINTS)
            }
        }
    }
}

private class ZeroingByteArrayOutputStream(initialCapacity: Int = 512) : ByteArrayOutputStream(initialCapacity) {
    override fun close() {
        buf.fill(0)
        count = 0
        super.close()
    }
}

internal class AndroidKeystoreSecretBox : SecretBox {
    override fun seal(plainText: ByteArray, associatedData: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, v2Key(createIfMissing = true))
        cipher.updateAAD(buildV2Aad(associatedData))
        val encrypted = cipher.doFinal(plainText)
        val iv = cipher.iv
        require(iv.size == V2_IV_LENGTH)
        require(encrypted.size in 16..MAX_ENCRYPTED_BYTES)
        return ByteArrayOutputStream().use { bytes ->
            DataOutputStream(bytes).use { output ->
                output.writeInt(FORMAT_VERSION_V2)
                output.writeInt(iv.size)
                output.write(iv)
                output.writeInt(encrypted.size)
                output.write(encrypted)
            }
            bytes.toByteArray()
        }
    }

    override fun open(sealed: ByteArray, associatedData: ByteArray): ByteArray =
        DataInputStream(ByteArrayInputStream(sealed)).use { input ->
            when (val formatVersion = input.readInt()) {
                FORMAT_VERSION_V1 -> {
                    val ivLength = input.readInt()
                    require(ivLength in 12..16 && ivLength <= input.available())
                    val iv = ByteArray(ivLength).also(input::readFully)
                    val encryptedLength = input.readInt()
                    require(encryptedLength in 16..MAX_ENCRYPTED_BYTES && encryptedLength <= input.available())
                    val encrypted = ByteArray(encryptedLength).also(input::readFully)
                    require(input.read() == -1)
                    val cipher = Cipher.getInstance(TRANSFORMATION)
                    cipher.init(Cipher.DECRYPT_MODE, v1KeyReadOnly(), GCMParameterSpec(GCM_TAG_LENGTH_BITS, iv))
                    cipher.doFinal(encrypted)
                }
                FORMAT_VERSION_V2 -> {
                    val ivLength = input.readInt()
                    require(ivLength == V2_IV_LENGTH && ivLength <= input.available())
                    val iv = ByteArray(ivLength).also(input::readFully)
                    val encryptedLength = input.readInt()
                    require(encryptedLength in 16..MAX_ENCRYPTED_BYTES && encryptedLength <= input.available())
                    val encrypted = ByteArray(encryptedLength).also(input::readFully)
                    require(input.read() == -1)
                    val cipher = Cipher.getInstance(TRANSFORMATION)
                    cipher.init(Cipher.DECRYPT_MODE, v2Key(createIfMissing = false), GCMParameterSpec(GCM_TAG_LENGTH_BITS, iv))
                    cipher.updateAAD(buildV2Aad(associatedData))
                    cipher.doFinal(encrypted)
                }
                else -> throw IllegalArgumentException("Unsupported secret format version: $formatVersion")
            }
        }

    override fun needsReSeal(sealed: ByteArray): Boolean {
        if (sealed.size < 4) return false
        val version = ((sealed[0].toInt() and 0xff) shl 24) or
            ((sealed[1].toInt() and 0xff) shl 16) or
            ((sealed[2].toInt() and 0xff) shl 8) or
            (sealed[3].toInt() and 0xff)
        return version == FORMAT_VERSION_V1
    }

    private fun buildV2Aad(associatedData: ByteArray): ByteArray = ByteArrayOutputStream().use { bytes ->
        DataOutputStream(bytes).use { output ->
            output.writeInt(FORMAT_VERSION_V2)
            output.writeUTF(KEY_ALIAS_V2)
            output.writeInt(associatedData.size)
            output.write(associatedData)
        }
        bytes.toByteArray()
    }

    private fun v1KeyReadOnly(): SecretKey = synchronized(keyLock) {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        if (!keyStore.containsAlias(KEY_ALIAS_V1)) {
            throw IllegalStateException("Legacy credential key is unavailable")
        }
        keyStore.getKey(KEY_ALIAS_V1, null) as? SecretKey
            ?: throw IllegalStateException("Legacy credential key is invalid")
    }

    private fun v2Key(createIfMissing: Boolean): SecretKey = synchronized(keyLock) {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        if (keyStore.containsAlias(KEY_ALIAS_V2)) {
            (keyStore.getKey(KEY_ALIAS_V2, null) as? SecretKey)?.let { return it }
        }
        if (!createIfMissing) {
            throw IllegalStateException("Credential key is unavailable")
        }
        KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE).run {
            init(
                KeyGenParameterSpec.Builder(
                    KEY_ALIAS_V2,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                )
                    .setKeySize(256)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setRandomizedEncryptionRequired(true)
                    .build(),
            )
            generateKey()
        }
    }

    internal companion object {
        private val keyLock = Any()
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val KEY_ALIAS_V1 = "kgs-notes-nextcloud-accounts-v1"
        const val KEY_ALIAS_V2 = "kgs-notes-nextcloud-accounts-v2"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val FORMAT_VERSION_V1 = 1
        const val FORMAT_VERSION_V2 = 2
        const val GCM_TAG_LENGTH_BITS = 128
        const val V2_IV_LENGTH = 12
        const val MAX_ENCRYPTED_BYTES = 1_048_576
    }
}
