package com.kgs.notes

import com.kgs.notes.engine.SourceId
import com.kgs.notes.nextcloud.NextcloudCredentials
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.nio.file.Files
import java.security.GeneralSecurityException
import java.util.Properties
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.io.path.readBytes
import kotlin.io.path.writeBytes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class NextcloudAccountStoreTest {
    @get:Rule
    val temporary = TemporaryFolder()

    @Test
    fun renamingSourceKeepsIdentityAndCredentials() {
        val root = temporary.newFolder("rename-accounts").toPath()
        val credentials = NextcloudCredentials("https://cloud.invalid/", "river", "secret")
        val store = NextcloudAccountStore(root, ReversibleTestSecretBox())
        val original = store.save("Home", credentials)

        val renamed = store.rename(original.profile.id, "Travel")
        val restored = NextcloudAccountStore(root, ReversibleTestSecretBox()).loadAll().single()

        assertEquals(original.profile.id, renamed.id)
        assertEquals("Travel", restored.profile.name)
        assertEquals(credentials.serverUrl, restored.credentials.serverUrl)
        assertEquals(credentials.loginName, restored.credentials.loginName)
        assertEquals(credentials.appPassword, restored.credentials.appPassword)
    }

    @Test
    fun reconnectingTheSameAccountRestoresOneEncryptedSource() {
        val root = temporary.newFolder("accounts").toPath()
        val credentials = NextcloudCredentials(
            serverUrl = "https://cloud.invalid/nextcloud/",
            loginName = "river",
            appPassword = "very-secret-app-password",
        )
        val store = NextcloudAccountStore(root, ReversibleTestSecretBox())

        val first = store.save("Home Cloud", credentials)
        val second = store.save("Renamed Cloud", credentials)
        val restored = NextcloudAccountStore(root, ReversibleTestSecretBox()).loadAll().single()

        assertEquals(first.profile.id, second.profile.id)
        assertEquals("Renamed Cloud", restored.profile.name)
        assertEquals(credentials.serverUrl, restored.credentials.serverUrl)
        assertEquals(credentials.loginName, restored.credentials.loginName)
        assertEquals(credentials.appPassword, restored.credentials.appPassword)
        val durableText = Files.walk(root).use { paths ->
            paths.filter(Files::isRegularFile)
                .map { String(Files.readAllBytes(it), Charsets.ISO_8859_1) }
                .toList()
                .joinToString()
        }
        assertFalse(durableText.contains(credentials.appPassword))
    }

    @Test
    fun constructorDoesNotCreateDirectoriesAndEmptyStoreLoadsCleanly() {
        val root = temporary.root.toPath().resolve("lazy-store")
        val store = NextcloudAccountStore(root, ReversibleTestSecretBox())

        assertFalse(Files.exists(root))
        assertTrue(store.loadAll().isEmpty())
        val missingId = SourceId("nextcloud-0123456789abcdef01234567")
        assertNull(store.load(missingId))
        store.remove(missingId)
        assertFalse(Files.exists(root))

        val saved = store.save("Cloud", NextcloudCredentials("https://cloud.invalid/", "river", "pw"))
        assertEquals(saved.profile.id, store.load(saved.profile.id)?.profile?.id)
        val fileCount = Files.walk(root).use { paths -> paths.filter(Files::isRegularFile).count() }
        assertEquals(2L, fileCount)
    }

    @Test
    fun loadByIdAndRenameDecryptOnlyTheTargetAccount() {
        val root = temporary.newFolder("single-decrypt").toPath()
        val box = ReversibleTestSecretBox()
        val store = NextcloudAccountStore(root, box)
        val alpha = store.save("Alpha", NextcloudCredentials("https://a.invalid/", "u1", "p1"))
        val beta = store.save("Beta", NextcloudCredentials("https://b.invalid/", "u2", "p2"))
        store.save("Gamma", NextcloudCredentials("https://c.invalid/", "u3", "p3"))

        box.openCount = 0
        val loadedBeta = store.load(beta.profile.id)
        assertNotNull(loadedBeta)
        assertEquals("Beta", loadedBeta!!.profile.name)
        assertEquals(1, box.openCount)

        box.openCount = 0
        val renamed = store.rename(alpha.profile.id, "Alpha Renamed")
        assertEquals("Alpha Renamed", renamed.name)
        assertEquals(1, box.openCount)

        box.openCount = 0
        val duplicate = runCatching { store.rename(alpha.profile.id, "beta") }.exceptionOrNull()
        assertTrue(duplicate is IllegalArgumentException)
        assertEquals("Source names must be unique", duplicate?.message)
        assertEquals(1, box.openCount)
    }

    @Test
    fun aadMismatchAndCrossAccountSecretSwapAreRejected() {
        val root = temporary.newFolder("swap-secrets").toPath()
        val store = NextcloudAccountStore(root, ReversibleTestSecretBox())
        val first = store.save("First", NextcloudCredentials("https://one.invalid/", "alice", "pw1"))
        val second = store.save("Second", NextcloudCredentials("https://two.invalid/", "bob", "pw2"))

        val firstSecret = root.resolve("secrets").resolve("${first.profile.id.value}.bin")
        val secondSecret = root.resolve("secrets").resolve("${second.profile.id.value}.bin")
        secondSecret.writeBytes(firstSecret.readBytes())

        assertNull(store.load(second.profile.id))
        assertEquals(listOf(first.profile.id), store.loadAll().map { it.profile.id })
    }

    @Test
    fun legacyV1SecretReSealsToV2OnLoad() {
        val root = temporary.newFolder("migrate-v1").toPath()
        val box = MigratingTestSecretBox()
        val store = NextcloudAccountStore(root, box)
        val credentials = NextcloudCredentials("https://cloud.invalid/", "river", "legacy-secret")
        val profile = store.profileFor("Legacy Cloud", credentials)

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
        val plain = ByteArrayOutputStream().use { out ->
            DataOutputStream(out).use { data ->
                data.writeInt(1)
                data.writeUTF(credentials.serverUrl)
                data.writeUTF(credentials.loginName)
                data.writeUTF(credentials.appPassword)
            }
            out.toByteArray()
        }
        val secretFile = secretsDir.resolve("${profile.id.value}.bin")
        secretFile.writeBytes(box.sealLegacyV1(plain))
        assertEquals(1, secretFile.readBytes()[0].toInt())

        val restored = store.load(profile.id)
        assertNotNull(restored)
        assertCredentialsEqual(credentials, restored!!.credentials)
        assertEquals(2, secretFile.readBytes()[0].toInt())
        assertEquals(1, box.sealV2Count)

        // Subsequent load does not re-seal an already migrated v2 blob.
        val reloaded = store.load(profile.id)
        assertCredentialsEqual(credentials, reloaded!!.credentials)
        assertEquals(1, box.sealV2Count)
    }

    @Test
    fun plaintextBuffersAreZeroedAfterSaveAndLoad() {
        val root = temporary.newFolder("zero-buffers").toPath()
        val box = ZeroingObservingSecretBox()
        val store = NextcloudAccountStore(root, box)
        val credentials = NextcloudCredentials("https://cloud.invalid/", "river", "zero-me-password")

        val saved = store.save("Zero", credentials)
        assertNotNull(box.lastSealPlainText)
        assertTrue(box.lastSealPlainText!!.all { it == 0.toByte() })

        val loaded = store.load(saved.profile.id)
        assertCredentialsEqual(credentials, loaded!!.credentials)
        assertNotNull(box.lastOpenPlainText)
        assertTrue(box.lastOpenPlainText!!.all { it == 0.toByte() })
    }

    @Test
    fun rejectsTamperedProfilesOversizedFilesTraversalIdsAndTrailingPayloadBytes() {
        val root = temporary.newFolder("validation").toPath()
        val box = ReversibleTestSecretBox()
        val store = NextcloudAccountStore(root, box)
        val credentials = NextcloudCredentials("https://cloud.invalid/", "river", "secret")
        val saved = store.save("Valid", credentials)

        val traversal = SourceId("../escape")
        assertNull(store.load(traversal))
        assertTrue(runCatching { store.remove(traversal) }.exceptionOrNull() is IllegalArgumentException)
        assertTrue(runCatching { store.rename(traversal, "X") }.exceptionOrNull() is IllegalArgumentException)

        // Tampered profile whose internal id disagrees with its filename.
        val profileFile = root.resolve("profiles").resolve("${saved.profile.id.value}.properties")
        val originalProfileBytes = profileFile.readBytes()
        val forged = Properties().apply {
            setProperty("schema", "1")
            setProperty("id", "nextcloud-000000000000000000000000")
            setProperty("name", "Forged")
        }
        Files.newBufferedWriter(profileFile, Charsets.UTF_8).use { forged.store(it, null) }
        assertNull(store.load(saved.profile.id))
        assertTrue(store.loadAll().isEmpty())

        // Oversized profile rejected before loading.
        profileFile.writeBytes(ByteArray(20_000) { 'a'.code.toByte() })
        assertNull(store.load(saved.profile.id))
        profileFile.writeBytes(originalProfileBytes)

        // Oversized secret file rejected before calling SecretBox.open.
        val secretFile = root.resolve("secrets").resolve("${saved.profile.id.value}.bin")
        val originalSecretBytes = secretFile.readBytes()
        secretFile.writeBytes(ByteArray(1_048_641))
        box.openCount = 0
        assertNull(store.load(saved.profile.id))
        assertEquals(0, box.openCount)

        // Trailing garbage byte inside decrypted payload is rejected.
        val aad = "kgs-notes-account-secret:${saved.profile.id.value}".toByteArray(Charsets.UTF_8)
        val withTrailing = box.open(originalSecretBytes, aad) + byteArrayOf(0x7f)
        secretFile.writeBytes(box.seal(withTrailing, aad))
        assertNull(store.load(saved.profile.id))

        // Decrypted credentials belonging to a different source ID are rejected even if AAD matched.
        val wrongCredPlain = ByteArrayOutputStream().use { out ->
            DataOutputStream(out).use { data ->
                data.writeInt(1)
                data.writeUTF("https://other.invalid/")
                data.writeUTF("mallory")
                data.writeUTF("secret")
            }
            out.toByteArray()
        }
        secretFile.writeBytes(box.seal(wrongCredPlain, aad))
        assertNull(store.load(saved.profile.id))

        // Restoring original secret recovers cleanly.
        secretFile.writeBytes(originalSecretBytes)
        val recovered = store.load(saved.profile.id)
        assertNotNull(recovered)
        assertCredentialsEqual(credentials, recovered!!.credentials)
    }

    @Test
    fun concurrentSavesLoadsAndRenamesStayConsistent() {
        val root = temporary.newFolder("concurrent-accounts").toPath()
        val store = NextcloudAccountStore(root, ReversibleTestSecretBox())
        val threads = 4
        val start = CountDownLatch(1)
        val done = CountDownLatch(threads)
        val errors = CopyOnWriteArrayList<Throwable>()

        for (index in 0 until threads) {
            Thread {
                try {
                    start.await(5, TimeUnit.SECONDS)
                    val credentials = NextcloudCredentials(
                        serverUrl = "https://cloud-$index.invalid/",
                        loginName = "user-$index",
                        appPassword = "password-$index",
                    )
                    val account = store.save("Source $index", credentials)
                    repeat(10) { step ->
                        store.rename(account.profile.id, "Source $index-$step")
                        val loaded = store.load(account.profile.id)
                        check(loaded != null && credentialsEqual(loaded.credentials, credentials))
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
        assertTrue(done.await(15, TimeUnit.SECONDS))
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

    private open class ReversibleTestSecretBox : SecretBox {
        @Volatile var openCount = 0

        override fun seal(plainText: ByteArray, associatedData: ByteArray): ByteArray =
            ByteArrayOutputStream().use { out ->
                DataOutputStream(out).use { data ->
                    data.writeInt(associatedData.size)
                    data.write(associatedData)
                    data.writeInt(plainText.size)
                    data.write(plainText.map { (it.toInt() xor 0x5A).toByte() }.toByteArray())
                }
                out.toByteArray()
            }

        override fun open(sealed: ByteArray, associatedData: ByteArray): ByteArray {
            openCount++
            return DataInputStream(ByteArrayInputStream(sealed)).use { data ->
                val aadLen = data.readInt()
                val storedAad = ByteArray(aadLen).also(data::readFully)
                if (!storedAad.contentEquals(associatedData)) {
                    throw GeneralSecurityException("AAD mismatch")
                }
                val cipherLen = data.readInt()
                val cipher = ByteArray(cipherLen).also(data::readFully)
                cipher.map { (it.toInt() xor 0x5A).toByte() }.toByteArray()
            }
        }
    }

    private class MigratingTestSecretBox : SecretBox {
        private val inner = ReversibleTestSecretBox()
        var sealV2Count = 0

        fun sealLegacyV1(plainText: ByteArray): ByteArray =
            byteArrayOf(1) + plainText.map { (it.toInt() xor 0x33).toByte() }.toByteArray()

        override fun seal(plainText: ByteArray, associatedData: ByteArray): ByteArray {
            sealV2Count++
            return byteArrayOf(2) + inner.seal(plainText, associatedData)
        }

        override fun open(sealed: ByteArray, associatedData: ByteArray): ByteArray = when (sealed[0].toInt()) {
            1 -> sealed.copyOfRange(1, sealed.size).map { (it.toInt() xor 0x33).toByte() }.toByteArray()
            2 -> inner.open(sealed.copyOfRange(1, sealed.size), associatedData)
            else -> throw IllegalArgumentException("Unknown test version")
        }

        override fun needsReSeal(sealed: ByteArray): Boolean = sealed.isNotEmpty() && sealed[0].toInt() == 1
    }

    private class ZeroingObservingSecretBox : SecretBox {
        private val inner = ReversibleTestSecretBox()
        var lastSealPlainText: ByteArray? = null
        var lastOpenPlainText: ByteArray? = null

        override fun seal(plainText: ByteArray, associatedData: ByteArray): ByteArray {
            lastSealPlainText = plainText
            return inner.seal(plainText, associatedData)
        }

        override fun open(sealed: ByteArray, associatedData: ByteArray): ByteArray {
            return inner.open(sealed, associatedData).also { lastOpenPlainText = it }
        }
    }
}
