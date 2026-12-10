package dev.eno2.openrgbremote.core.data

import dev.eno2.openrgbremote.core.data.ssh.SecretStore
import dev.eno2.openrgbremote.core.data.ssh.SshCredentials
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SshCredentialsTest {

    private class MemoryStore : SecretStore {
        val values = mutableMapOf<String, String>()
        override suspend fun get(name: String) = values[name]
        override suspend fun put(name: String, value: String?) {
            if (value == null) values.remove(name) else values[name] = value
        }
    }

    /** Like KeystoreSecretStore after a restore on a new device: the key is gone, every read yields null. */
    private class UnreadableStore : SecretStore {
        override suspend fun get(name: String): String? = null
        override suspend fun put(name: String, value: String?) = Unit
    }

    @Test
    fun passwordRoundTrip() = runTest {
        val credentials = SshCredentials(MemoryStore())
        credentials.setPassword(1, "secret")
        assertEquals("secret", credentials.password(1))
    }

    @Test
    fun passwordsAreSeparatePerServer() = runTest {
        val credentials = SshCredentials(MemoryStore())
        credentials.setPassword(1, "a")
        credentials.setPassword(2, "b")
        assertEquals("a", credentials.password(1))
        assertEquals("b", credentials.password(2))
    }

    @Test
    fun deletingPasswordRemovesIt() = runTest {
        val store = MemoryStore()
        val credentials = SshCredentials(store)
        credentials.setPassword(1, "secret")
        credentials.setPassword(1, null)
        assertNull(credentials.password(1))
        assertTrue(store.values.isEmpty())
    }

    @Test
    fun emptyPasswordIsTreatedAsDeleted() = runTest {
        val credentials = SshCredentials(MemoryStore())
        credentials.setPassword(1, "secret")
        credentials.setPassword(1, "")
        assertNull(credentials.password(1))
    }

    @Test
    fun keyPairIsStableAcrossCallsAndInstances() = runTest {
        val store = MemoryStore()
        val first = SshCredentials(store).appKeyPair()
        val second = SshCredentials(store).appKeyPair()
        assertTrue(first.publicKey.startsWith("ssh-ed25519 "))
        assertEquals(first.publicKey, second.publicKey)
        assertContentEquals(first.privateKey, second.privateKey)
        assertEquals(first.publicKey, SshCredentials(store).appPublicKey())
    }

    @Test
    fun unreadableStoreMeansNoPassword() = runTest {
        val credentials = SshCredentials(UnreadableStore())
        credentials.setPassword(1, "secret")
        assertNull(credentials.password(1))
    }

    @Test
    fun unreadableStoreGeneratesFreshKeyInsteadOfCrashing() = runTest {
        val credentials = SshCredentials(UnreadableStore())
        val first = credentials.appKeyPair()
        val second = credentials.appKeyPair()
        assertTrue(first.publicKey.startsWith("ssh-ed25519 "))
        assertNotEquals(first.publicKey, second.publicKey)
    }

    @Test
    fun halfLostKeyPairIsRegenerated() = runTest {
        val store = MemoryStore()
        val original = SshCredentials(store).appKeyPair()
        store.values.remove("app_key_private")
        val regenerated = SshCredentials(store).appKeyPair()
        assertNotEquals(original.publicKey, regenerated.publicKey)
        assertEquals(regenerated.publicKey, SshCredentials(store).appKeyPair().publicKey)
    }
}
