package dev.jvmguard.collector.connection

import dev.jvmguard.agent.comm.JvmGuardKeyManager
import dev.jvmguard.common.JvmGuardProperties
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.InetAddress
import java.nio.file.Path
import java.security.KeyStore
import java.security.KeyStoreException
import java.security.cert.X509Certificate
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSession
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

class SslManagerTest {

    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `post quantum identities preserve classical identities and upgrades are idempotent`() {
        val manager = createManager()
        val serverFile = manager.getServerKeystore()
        val agentFile = manager.getAgentKeystore()
        val classicalServer = readIdentity(serverFile, JvmGuardKeyManager.JVMGUARD_KEY)
        val classicalAgent = readIdentity(agentFile, JvmGuardKeyManager.JVMGUARD_KEY)
        assertCredentials(manager)

        val serverBytes = serverFile.readBytes()
        val agentBytes = agentFile.readBytes()
        assertFalse(manager.addPostQuantumVmCertificates())
        assertArrayEquals(serverBytes, serverFile.readBytes())
        assertArrayEquals(agentBytes, agentFile.readBytes())

        removePostQuantumEntries(serverFile)
        removePostQuantumEntries(agentFile)
        assertTrue(manager.addPostQuantumVmCertificates())
        assertCredentials(manager)
        assertEquals(classicalServer, readIdentity(serverFile, JvmGuardKeyManager.JVMGUARD_KEY))
        assertEquals(classicalAgent, readIdentity(agentFile, JvmGuardKeyManager.JVMGUARD_KEY))

        val partialAgentStore = readKeyStore(agentFile)
        partialAgentStore.deleteEntry(JvmGuardKeyManager.JVMGUARD_KEY_MLDSA)
        writeKeyStore(agentFile, partialAgentStore)
        assertTrue(manager.addPostQuantumVmCertificates())
        assertCredentials(manager)
        assertEquals(classicalServer, readIdentity(serverFile, JvmGuardKeyManager.JVMGUARD_KEY))
        assertEquals(classicalAgent, readIdentity(agentFile, JvmGuardKeyManager.JVMGUARD_KEY))
        assertNoTemporaryKeyStores(manager)
    }

    @Test
    fun `mutual TLS negotiates the best authentication supported by the runtime`() {
        val manager = createManager()
        val (client, server) = handshake(manager)
        val expectedSignature = if (supportsMlDsaTls()) JvmGuardKeyManager.ML_DSA_ALGORITHM else "SHA256withRSA"

        for (session in listOf(client, server)) {
            assertEquals("TLSv1.3", session.protocol)
            assertEquals(expectedSignature, session.localCertificate.sigAlgName)
            assertEquals(expectedSignature, session.peerCertificate.sigAlgName)
        }
    }

    @Test
    fun `TLSv1-2 retains classical authentication with post quantum credentials`() {
        val manager = createManager()
        val (client, server) = handshake(manager, protocols = listOf("TLSv1.2"))

        for (session in listOf(client, server)) {
            assertEquals("TLSv1.2", session.protocol)
            assertEquals("SHA256withRSA", session.localCertificate.sigAlgName)
            assertEquals("SHA256withRSA", session.peerCertificate.sigAlgName)
        }
    }

    @Test
    fun `legacy credentials retain classical authentication on every runtime`() {
        val manager = createManager()
        removePostQuantumEntries(manager.getServerKeystore())
        removePostQuantumEntries(manager.getAgentKeystore())

        val (client, server) = handshake(manager)
        for (session in listOf(client, server)) {
            assertEquals("TLSv1.3", session.protocol)
            assertEquals("SHA256withRSA", session.localCertificate.sigAlgName)
            assertEquals("SHA256withRSA", session.peerCertificate.sigAlgName)
        }
    }

    @Test
    fun `upgraded server accepts an agent with legacy credentials`() {
        val manager = createManager()
        removePostQuantumEntries(manager.getAgentKeystore())

        val (client, server) = handshake(manager)
        for (session in listOf(client, server)) {
            assertEquals("TLSv1.3", session.protocol)
            assertEquals("SHA256withRSA", session.localCertificate.sigAlgName)
            assertEquals("SHA256withRSA", session.peerCertificate.sigAlgName)
        }
    }

    @Test
    fun `stale post quantum pins retry with classical authentication`() {
        assumeTrue(supportsMlDsaTls())
        val manager = createManager()
        val staleAgentStore = manager.getAgentKeystore().copyTo(tempDir.resolve("stale-agent.ks").toFile())
        removePostQuantumEntries(manager.getServerKeystore())
        removePostQuantumEntries(manager.getAgentKeystore())
        assertTrue(manager.addPostQuantumVmCertificates())

        val clientSocketFactory = JvmGuardKeyManager.getSocketFactory(staleAgentStore)
        assertThrows(IOException::class.java) {
            handshake(manager, clientSocketFactory = clientSocketFactory)
        }
        assertTrue(clientSocketFactory.disableMlDsaForRetry())

        val (client, server) = handshake(manager, clientSocketFactory = clientSocketFactory)
        for (session in listOf(client, server)) {
            assertEquals("TLSv1.3", session.protocol)
            assertEquals("SHA256withRSA", session.localCertificate.sigAlgName)
            assertEquals("SHA256withRSA", session.peerCertificate.sigAlgName)
        }
    }

    @Test
    fun `mismatched post quantum pins fail without modifying either store`() {
        val manager = createManager()
        val serverFile = manager.getServerKeystore()
        val agentFile = manager.getAgentKeystore()
        val serverStore = readKeyStore(serverFile)
        serverStore.setCertificateEntry(
            JvmGuardKeyManager.JVMGUARD_MLDSA,
            serverStore.getCertificate(JvmGuardKeyManager.JVMGUARD_KEY_MLDSA),
        )
        writeKeyStore(serverFile, serverStore)
        val serverBytes = serverFile.readBytes()
        val agentBytes = agentFile.readBytes()

        val error = assertThrows(KeyStoreException::class.java) {
            manager.addPostQuantumVmCertificates()
        }
        assertEquals("Mismatched ML-DSA certificate pin in server.ks", error.message)
        assertArrayEquals(serverBytes, serverFile.readBytes())
        assertArrayEquals(agentBytes, agentFile.readBytes())
    }

    private fun assertNoTemporaryKeyStores(manager: SslManager) {
        val temporaryFiles = manager.getServerKeystore().parentFile.listFiles { _, name -> name.endsWith(".tmp") }.orEmpty()
        assertTrue(temporaryFiles.isEmpty())
    }

    private fun createManager(): SslManager {
        val manager = SslManager(tempDir.toFile(), JvmGuardProperties())
        manager.generateVmCertificates()
        assertTrue(manager.addPostQuantumVmCertificates())
        return manager
    }

    private fun assertCredentials(manager: SslManager) {
        val serverStore = readKeyStore(manager.getServerKeystore())
        val agentStore = readKeyStore(manager.getAgentKeystore())
        val serverCertificate = serverStore.getCertificate(JvmGuardKeyManager.JVMGUARD_KEY_MLDSA) as X509Certificate
        val agentCertificate = agentStore.getCertificate(JvmGuardKeyManager.JVMGUARD_KEY_MLDSA) as X509Certificate

        assertEquals(JvmGuardKeyManager.ML_DSA_ALGORITHM, serverCertificate.sigAlgName)
        assertEquals(JvmGuardKeyManager.ML_DSA_ALGORITHM, agentCertificate.sigAlgName)
        assertEquals(serverCertificate, agentStore.getCertificate(JvmGuardKeyManager.JVMGUARD_MLDSA))
        assertEquals(agentCertificate, serverStore.getCertificate(JvmGuardKeyManager.JVMGUARD_MLDSA))
        assertTrue(serverStore.isKeyEntry(JvmGuardKeyManager.JVMGUARD_KEY))
        assertTrue(agentStore.isKeyEntry(JvmGuardKeyManager.JVMGUARD_KEY))
    }

    private fun handshake(
        manager: SslManager,
        clientSocketFactory: SSLSocketFactory = JvmGuardKeyManager.getSocketFactory(manager.getAgentKeystore()),
        protocols: List<String> = emptyList(),
    ): Pair<SessionInfo, SessionInfo> {
        val serverContext = JvmGuardKeyManager.getContext(manager.getServerKeystore())
        val serverSocket = serverContext.serverSocketFactory.createServerSocket(0, 1, InetAddress.getLoopbackAddress()) as SSLServerSocket
        serverSocket.needClientAuth = true
        serverSocket.soTimeout = 10_000
        if (protocols.isNotEmpty()) {
            serverSocket.enabledProtocols = protocols.toTypedArray()
        }
        val executor = Executors.newSingleThreadExecutor()
        var acceptedSocket: SSLSocket? = null
        try {
            val serverResult = executor.submit<SessionInfo> {
                val socket = serverSocket.accept() as SSLSocket
                acceptedSocket = socket
                socket.soTimeout = 10_000
                socket.startHandshake()
                socket.session.info()
            }
            (clientSocketFactory.createSocket(InetAddress.getLoopbackAddress(), serverSocket.localPort) as SSLSocket).use { socket ->
                socket.soTimeout = 10_000
                if (protocols.isNotEmpty()) {
                    socket.enabledProtocols = protocols.toTypedArray()
                }
                socket.startHandshake()
                val clientInfo = socket.session.info()
                return clientInfo to serverResult.get(10, TimeUnit.SECONDS)
            }
        } finally {
            acceptedSocket?.close()
            serverSocket.close()
            executor.shutdownNow()
        }
    }

    private fun supportsMlDsaTls(): Boolean {
        val context = SSLContext.getInstance("TLS")
        context.init(null, null, null)
        return context.supportedSSLParameters.signatureSchemes?.contains("mldsa87") == true
    }

    private fun removePostQuantumEntries(file: File) {
        val keyStore = readKeyStore(file)
        keyStore.deleteEntry(JvmGuardKeyManager.JVMGUARD_KEY_MLDSA)
        keyStore.deleteEntry(JvmGuardKeyManager.JVMGUARD_MLDSA)
        writeKeyStore(file, keyStore)
    }

    private fun writeKeyStore(file: File, keyStore: KeyStore) {
        FileOutputStream(file).use { output ->
            keyStore.store(output, JvmGuardKeyManager.JVMGUARD.toCharArray())
        }
    }

    private fun readIdentity(file: File, alias: String): Identity {
        val keyStore = readKeyStore(file)
        val privateKey = keyStore.getKey(alias, JvmGuardKeyManager.JVMGUARD.toCharArray())
        val certificate = keyStore.getCertificate(alias) as X509Certificate
        return Identity(privateKey.encoded, certificate)
    }

    private fun readKeyStore(file: File): KeyStore {
        val keyStore = KeyStore.getInstance("JKS")
        FileInputStream(file).use { input ->
            keyStore.load(input, JvmGuardKeyManager.JVMGUARD.toCharArray())
        }
        return keyStore
    }

    private fun SSLSession.info() = SessionInfo(
        protocol,
        localCertificates[0] as X509Certificate,
        peerCertificates[0] as X509Certificate,
    )

    private data class Identity(val privateKey: ByteArray, val certificate: X509Certificate) {
        override fun equals(other: Any?): Boolean =
            other is Identity && privateKey.contentEquals(other.privateKey) && certificate == other.certificate

        override fun hashCode(): Int = 31 * privateKey.contentHashCode() + certificate.hashCode()
    }

    private data class SessionInfo(
        val protocol: String,
        val localCertificate: X509Certificate,
        val peerCertificate: X509Certificate,
    )
}
