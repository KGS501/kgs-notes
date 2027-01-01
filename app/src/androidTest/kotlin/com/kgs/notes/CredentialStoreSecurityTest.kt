package com.kgs.notes

import android.app.Application
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyInfo
import android.security.keystore.KeyProperties
import androidx.test.core.app.ApplicationProvider
import com.kgs.notes.nextcloud.NextcloudCredentials
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.util.Properties
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import kotlin.io.path.deleteRecursively
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readBytes
import kotlin.io.path.writeBytes
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Platform credential-store boundaries with the real Android Keystore.
 *
 * Each test uses a private temporary store root and never deletes the Keystore key,
 * so connected Sources of an installed debug build are left untouched.
 */
@OptIn(kotlin.io.path.ExperimentalPathApi::class)
class CredentialStoreSecurityTest {
    private val application = ApplicationProvider.getApplicationContext<Application>()
    private lateinit var root: Path

    private val credentials = NextcloudCredentials(
        serverUrl = "https://cloud.invalid/",
        loginName = "kgs-security-login-name",
        appPassword = "kgs-security-app-password-0123456789",
    )

    @Before fun createRoot() {
        root = Files.createTempDirectory(application.noBackupFilesDir.toPath(), "credential-security-")
    }

    @After fun deleteRoot() {
        root.deleteRecursively()
    }

    @Test fun storedFilesNeverContainCredentialsInPlainText() {
        NextcloudAccountStore(root).save("Security test", credentials)

        val files = Files.walk(root).use { paths -> paths.filter(Files::isRegularFile).collect(java.util.stream.Collectors.toList()) }
        assertEquals("Expected one profile and one sealed secret", 2, files.size)
        for (file in files) {
            val bytes = file.readBytes()
            for (secret in listOf(credentials.appPassword, credentials.loginName, "cloud.invalid")) {
                assertFalse("$file must not contain '$secret' in plain text", bytes.contains(secret.toByteArray()))
                assertFalse(
                    "$file must not contain '$secret' as UTF-16",
                    bytes.contains(secret.toByteArray(Charsets.UTF_16BE)),
                )
            }
        }
    }

    @Test fun sealingTheSameCredentialsTwiceUsesAFreshNonce() {
        val store = NextcloudAccountStore(root)
        store.save("Security test", credentials)
        val first = secretFile().readBytes()
        store.save("Security test", credentials)
        val second = secretFile().readBytes()
        assertFalse("AES-GCM must not reuse an IV for the same key", first.contentEquals(second))
    }

    @Test fun tamperedSecretIsRejectedAndTheStoreRecoversOnReconnect() {
        NextcloudAccountStore(root).save("Security test", credentials)
        val secret = secretFile()
        val bytes = secret.readBytes()
        bytes[bytes.lastIndex] = (bytes[bytes.lastIndex].toInt() xor 0x01).toByte()
        secret.writeBytes(bytes)

        val reopened = NextcloudAccountStore(root)
        assertTrue("A modified ciphertext must fail authentication", reopened.loadAll().isEmpty())

        reopened.save("Security test", credentials)
        val restored = NextcloudAccountStore(root).loadAll().single()
        assertEquals(credentials.appPassword, restored.credentials.appPassword)
    }

    @Test fun truncatedOrOversizedSecretsAreRejectedWithoutCrashing() {
        val store = NextcloudAccountStore(root)
        store.save("Security test", credentials)
        val secret = secretFile()
        val original = secret.readBytes()

        secret.writeBytes(original.copyOf(original.size / 2))
        assertTrue(NextcloudAccountStore(root).loadAll().isEmpty())

        secret.writeBytes(original + ByteArray(1))
        assertTrue("Trailing data must be rejected", NextcloudAccountStore(root).loadAll().isEmpty())

        secret.writeBytes(ByteArray(0))
        assertTrue(NextcloudAccountStore(root).loadAll().isEmpty())
    }

    @Test fun profileWithoutSecretIsSkippedAndOtherSourcesStillLoad() {
        val store = NextcloudAccountStore(root)
        store.save("Broken", credentials)
        Files.delete(secretFile())
        store.save("Healthy", NextcloudCredentials(
            serverUrl = credentials.serverUrl,
            loginName = "kgs-security-second-login",
            appPassword = credentials.appPassword,
        ))

        val loaded = NextcloudAccountStore(root).loadAll()
        assertEquals(listOf("Healthy"), loaded.map { it.profile.name })
    }

    @Test fun storeLivesOutsideBackedUpAppStorage() {
        val backedUp = application.filesDir.resolve("local-source").canonicalFile
        val accounts = application.noBackupFilesDir.resolve("nextcloud-accounts").canonicalFile
        assertFalse(
            "Credentials must not be stored below the backed-up Local Source",
            accounts.path.startsWith(backedUp.path),
        )
        assertTrue(
            "The account store must live in noBackupFilesDir",
            accounts.path.startsWith(application.noBackupFilesDir.canonicalPath),
        )
    }

    @Test fun v2KeyUses256BitAesGcmInAndroidKeystore() {
        NextcloudAccountStore(root).save("Key check", credentials)
        val keyStore = KeyStore.getInstance(AndroidKeystoreSecretBox.ANDROID_KEYSTORE).apply { load(null) }
        val key = keyStore.getKey(AndroidKeystoreSecretBox.KEY_ALIAS_V2, null) as SecretKey
        val factory = SecretKeyFactory.getInstance(key.algorithm, AndroidKeystoreSecretBox.ANDROID_KEYSTORE)
        val info = factory.getKeySpec(key, KeyInfo::class.java) as KeyInfo
        assertEquals(256, info.keySize)
        assertTrue(info.blockModes.contains(KeyProperties.BLOCK_MODE_GCM))
    }

    @Test fun ciphertextIsBoundToAccountViaAadAndCrossAccountSwapIsRejected() {
        val box = AndroidKeystoreSecretBox()
        val plain = "account-secret-payload".toByteArray(Charsets.UTF_8)
        val aadA = "kgs-notes-account-secret:account-a".toByteArray(Charsets.UTF_8)
        val aadB = "kgs-notes-account-secret:account-b".toByteArray(Charsets.UTF_8)
        val sealed = box.seal(plain, aadA)
        assertArrayEquals(plain, box.open(sealed, aadA))
        val mismatched = runCatching { box.open(sealed, aadB) }.exceptionOrNull()
        assertTrue("Expected AEAD authentication failure, got $mismatched", mismatched is GeneralSecurityException)

        val store = NextcloudAccountStore(root)
        val first = store.save("First", credentials)
        val second = store.save(
            "Second",
            NextcloudCredentials(credentials.serverUrl, "kgs-security-other-login", "other-password"),
        )
        val firstSecret = root.resolve("secrets").resolve("${first.profile.id.value}.bin")
        val secondSecret = root.resolve("secrets").resolve("${second.profile.id.value}.bin")
        secondSecret.writeBytes(firstSecret.readBytes())

        assertNull(store.load(second.profile.id))
        assertEquals(listOf(first.profile.id), store.loadAll().map { it.profile.id })
    }

    @Test fun legacyV1SecretMigratesTransparentlyToV2OnLoad() {
        val keyStore = KeyStore.getInstance(AndroidKeystoreSecretBox.ANDROID_KEYSTORE).apply { load(null) }
        val v1Existed = keyStore.containsAlias(AndroidKeystoreSecretBox.KEY_ALIAS_V1)
        try {
            val v1Key: SecretKey = if (v1Existed) {
                keyStore.getKey(AndroidKeystoreSecretBox.KEY_ALIAS_V1, null) as SecretKey
            } else {
                KeyGenerator.getInstance(
                    KeyProperties.KEY_ALGORITHM_AES,
                    AndroidKeystoreSecretBox.ANDROID_KEYSTORE,
                ).run {
                    init(
                        KeyGenParameterSpec.Builder(
                            AndroidKeystoreSecretBox.KEY_ALIAS_V1,
                            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                        )
                            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                            .setRandomizedEncryptionRequired(true)
                            .build(),
                    )
                    generateKey()
                }
            }

            val store = NextcloudAccountStore(root)
            val profile = store.profileFor("Legacy account", credentials)
            val plain = ByteArrayOutputStream().use { out ->
                DataOutputStream(out).use { data ->
                    data.writeInt(1)
                    data.writeUTF(credentials.serverUrl)
                    data.writeUTF(credentials.loginName)
                    data.writeUTF(credentials.appPassword)
                }
                out.toByteArray()
            }
            val cipher = Cipher.getInstance(AndroidKeystoreSecretBox.TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, v1Key)
            val encrypted = cipher.doFinal(plain)
            val v1Blob = ByteArrayOutputStream().use { out ->
                DataOutputStream(out).use { data ->
                    data.writeInt(AndroidKeystoreSecretBox.FORMAT_VERSION_V1)
                    data.writeInt(cipher.iv.size)
                    data.write(cipher.iv)
                    data.writeInt(encrypted.size)
                    data.write(encrypted)
                }
                out.toByteArray()
            }

            val profilesDir = Files.createDirectories(root.resolve("profiles"))
            val secretsDir = Files.createDirectories(root.resolve("secrets"))
            val properties = Properties().apply {
                setProperty("schema", "1")
                setProperty("id", profile.id.value)
                setProperty("name", profile.name)
            }
            Files.newBufferedWriter(profilesDir.resolve("${profile.id.value}.properties"), Charsets.UTF_8).use {
                properties.store(it, null)
            }
            val secretPath = secretsDir.resolve("${profile.id.value}.bin")
            secretPath.writeBytes(v1Blob)
            assertEquals(AndroidKeystoreSecretBox.FORMAT_VERSION_V1, readFormatVersion(secretPath.readBytes()))

            val restored = NextcloudAccountStore(root).loadAll().single()
            assertCredentialsEqual(credentials, restored.credentials)
            assertEquals(AndroidKeystoreSecretBox.FORMAT_VERSION_V2, readFormatVersion(secretPath.readBytes()))

            if (!v1Existed) {
                keyStore.deleteEntry(AndroidKeystoreSecretBox.KEY_ALIAS_V1)
                val afterV1Removed = NextcloudAccountStore(root).loadAll().single()
                assertCredentialsEqual(credentials, afterV1Removed.credentials)
            }
        } finally {
            if (!v1Existed && keyStore.containsAlias(AndroidKeystoreSecretBox.KEY_ALIAS_V1)) {
                keyStore.deleteEntry(AndroidKeystoreSecretBox.KEY_ALIAS_V1)
            }
        }
    }

    @Test fun concurrentSavesAndLoadsRemainConsistent() {
        val store = NextcloudAccountStore(root)
        val threads = 4
        val start = CountDownLatch(1)
        val done = CountDownLatch(threads)
        val errors = CopyOnWriteArrayList<Throwable>()

        for (index in 0 until threads) {
            Thread {
                try {
                    start.await(5, TimeUnit.SECONDS)
                    val accountCredentials = NextcloudCredentials(
                        serverUrl = "https://cloud-$index.invalid/",
                        loginName = "kgs-concurrent-user-$index",
                        appPassword = "kgs-concurrent-password-$index",
                    )
                    val saved = store.save("Concurrent $index", accountCredentials)
                    repeat(5) { step ->
                        store.rename(saved.profile.id, "Concurrent $index-$step")
                        val loaded = store.load(saved.profile.id)
                        check(loaded != null && credentialsEqual(loaded.credentials, accountCredentials))
                        store.loadAll()
                    }
                } catch (t: Throwable) {
                    errors.add(t)
                } finally {
                    done.countDown()
                }
            }.start()
        }
        start.countDown()
        assertTrue(done.await(30, TimeUnit.SECONDS))
        assertTrue("Unexpected concurrent errors: $errors", errors.isEmpty())
        assertEquals(threads, store.loadAll().size)
    }

    private fun assertCredentialsEqual(expected: NextcloudCredentials, actual: NextcloudCredentials) {
        assertEquals(expected.serverUrl, actual.serverUrl)
        assertEquals(expected.loginName, actual.loginName)
        assertEquals(expected.appPassword, actual.appPassword)
    }

    private fun credentialsEqual(a: NextcloudCredentials, b: NextcloudCredentials): Boolean =
        a.serverUrl == b.serverUrl && a.loginName == b.loginName && a.appPassword == b.appPassword

    private fun readFormatVersion(bytes: ByteArray): Int =
        DataInputStream(ByteArrayInputStream(bytes)).use { it.readInt() }

    private fun secretFile(): Path = root.resolve("secrets").listDirectoryEntries("*.bin").single()

    private fun ByteArray.contains(needle: ByteArray): Boolean {
        if (needle.isEmpty() || needle.size > size) return false
        return (0..size - needle.size).any { start ->
            needle.indices.all { offset -> this[start + offset] == needle[offset] }
        }
    }
}
