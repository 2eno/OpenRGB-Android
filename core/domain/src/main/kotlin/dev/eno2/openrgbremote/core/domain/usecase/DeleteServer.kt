package dev.eno2.openrgbremote.core.domain.usecase

import dev.eno2.openrgbremote.core.domain.repository.ServerRepository
import dev.eno2.openrgbremote.core.domain.repository.SshCredentialRepository

/** Removes a server and its stored jump host password. The app key pair is shared and stays. */
class DeleteServer(
    private val servers: ServerRepository,
    private val credentials: SshCredentialRepository,
) {
    suspend operator fun invoke(id: Long) {
        // Password first: if this is interrupted, the server is still listed and can be deleted again.
        credentials.setPassword(id, null)
        servers.delete(id)
    }
}
