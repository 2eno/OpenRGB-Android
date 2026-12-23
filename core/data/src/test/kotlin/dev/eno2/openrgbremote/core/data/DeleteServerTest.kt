package dev.eno2.openrgbremote.core.data

import dev.eno2.openrgbremote.core.data.ssh.SecretStore
import dev.eno2.openrgbremote.core.data.ssh.SshCredentials
import dev.eno2.openrgbremote.core.domain.model.Server
import dev.eno2.openrgbremote.core.domain.testing.FakeServerRepository
import dev.eno2.openrgbremote.core.domain.usecase.DeleteServer
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull

class DeleteServerTest {

    private class MemoryStore : SecretStore {
        val values = mutableMapOf<String, String>()
        override suspend fun get(name: String) = values[name]
        override suspend fun put(name: String, value: String?) {
            if (value == null) values.remove(name) else values[name] = value
        }
    }

    @Test
    fun deletingAServerRemovesOnlyItsPassword() = runTest {
        val credentials = SshCredentials(MemoryStore())
        val servers = FakeServerRepository(listOf(Server(1, "PC", "a"), Server(2, "Desk", "b")))
        val keyPair = credentials.appKeyPair()
        credentials.setPassword(1, "first")
        credentials.setPassword(2, "second")

        DeleteServer(servers, credentials)(1)

        assertNull(servers.getServer(1))
        assertNull(credentials.password(1))
        assertEquals("second", credentials.password(2))
        val keyPairAfter = credentials.appKeyPair()
        assertEquals(keyPair.publicKey, keyPairAfter.publicKey)
        assertContentEquals(keyPair.privateKey, keyPairAfter.privateKey)
    }
}
