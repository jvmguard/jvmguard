package dev.jvmguard.agent.comm

import dev.jvmguard.collector.connection.SslManager
import dev.jvmguard.common.JvmGuardProperties
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertDoesNotThrow
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.file.Path
import java.security.KeyStore
import java.security.cert.CertificateException
import java.security.cert.X509Certificate

class JvmGuardKeyManagerTest {

    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `ML-DSA identities are selected without requiring ML-DSA TLS support`() {
        val keyStore = readKeyStore(createManager().getAgentKeystore())
        val keyManager = JvmGuardKeyManager(keyStore)
        val trustManager = JvmGuardTrustManager(keyStore)
        val mlDsaCertificate = keyStore.getCertificate(JvmGuardKeyManager.JVMGUARD_KEY_MLDSA) as X509Certificate
        val trustedMlDsaCertificate = keyStore.getCertificate(JvmGuardKeyManager.JVMGUARD_MLDSA) as X509Certificate

        assertArrayEquals(arrayOf(JvmGuardKeyManager.JVMGUARD_KEY_MLDSA), keyManager.getClientAliases("ML-DSA", null))
        assertArrayEquals(arrayOf(JvmGuardKeyManager.JVMGUARD_KEY_MLDSA), keyManager.getServerAliases("ML-DSA", null))
        assertEquals(JvmGuardKeyManager.JVMGUARD_KEY_MLDSA, keyManager.chooseClientAlias(arrayOf("ML-DSA"), null, null))
        assertEquals(JvmGuardKeyManager.JVMGUARD_KEY_MLDSA, keyManager.chooseServerAlias("ML-DSA", null, null))
        assertEquals("ML-DSA", keyManager.getPrivateKey(JvmGuardKeyManager.JVMGUARD_KEY_MLDSA).algorithm)
        assertArrayEquals(arrayOf(mlDsaCertificate), keyManager.getCertificateChain(JvmGuardKeyManager.JVMGUARD_KEY_MLDSA))
        assertDoesNotThrow { trustManager.checkServerTrusted(arrayOf(trustedMlDsaCertificate), "ML-DSA") }
        assertDoesNotThrow { trustManager.checkClientTrusted(arrayOf(trustedMlDsaCertificate), "ML-DSA") }
    }

    @Test
    fun `legacy stores only select classical identities and reject ML-DSA pins`() {
        val agentFile = createManager().getAgentKeystore()
        val keyStore = readKeyStore(agentFile)
        val mlDsaCertificate = keyStore.getCertificate(JvmGuardKeyManager.JVMGUARD_KEY_MLDSA) as X509Certificate
        keyStore.deleteEntry(JvmGuardKeyManager.JVMGUARD_KEY_MLDSA)
        keyStore.deleteEntry(JvmGuardKeyManager.JVMGUARD_MLDSA)
        writeKeyStore(agentFile, keyStore)

        val legacyStore = readKeyStore(agentFile)
        val keyManager = JvmGuardKeyManager(legacyStore)
        val trustManager = JvmGuardTrustManager(legacyStore)
        assertNull(keyManager.getClientAliases("ML-DSA", null))
        assertNull(keyManager.getServerAliases("ML-DSA", null))
        assertNull(keyManager.chooseClientAlias(arrayOf("ML-DSA"), null, null))
        assertNull(keyManager.chooseServerAlias("ML-DSA", null, null))
        assertEquals(JvmGuardKeyManager.JVMGUARD_KEY, keyManager.chooseClientAlias(arrayOf("RSA"), null, null))
        assertEquals(JvmGuardKeyManager.JVMGUARD_KEY, keyManager.chooseServerAlias("RSA", null, null))
        assertThrows(CertificateException::class.java) {
            trustManager.checkServerTrusted(arrayOf(mlDsaCertificate), "ML-DSA")
        }
        assertThrows(CertificateException::class.java) {
            trustManager.checkClientTrusted(arrayOf(mlDsaCertificate), "ML-DSA")
        }
    }

    private fun createManager(): SslManager {
        val manager = SslManager(tempDir.toFile(), JvmGuardProperties())
        manager.generateVmCertificates()
        assertTrue(manager.addPostQuantumVmCertificates())
        return manager
    }

    private fun readKeyStore(file: File): KeyStore {
        val keyStore = KeyStore.getInstance("JKS")
        FileInputStream(file).use { input ->
            keyStore.load(input, JvmGuardKeyManager.JVMGUARD.toCharArray())
        }
        return keyStore
    }

    private fun writeKeyStore(file: File, keyStore: KeyStore) {
        FileOutputStream(file).use { output ->
            keyStore.store(output, JvmGuardKeyManager.JVMGUARD.toCharArray())
        }
    }
}
