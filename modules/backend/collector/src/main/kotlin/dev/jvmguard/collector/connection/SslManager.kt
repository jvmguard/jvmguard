package dev.jvmguard.collector.connection

import dev.jvmguard.agent.comm.JvmGuardKeyManager
import dev.jvmguard.common.JvmGuardProperties
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.SubjectPublicKeyInfo
import org.bouncycastle.cert.X509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.stereotype.Component
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.math.BigInteger
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.KeyStoreException
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.Certificate
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.time.Instant
import java.util.*
import java.util.concurrent.TimeUnit

@Component
class SslManager(
    @Qualifier("dataDirectory") dataDirectory: File,
    properties: JvmGuardProperties,
) {
    private val pastValidity: Long = TimeUnit.DAYS.toMillis(properties.certPastValidity.toLong())
    private val validity: Long = TimeUnit.DAYS.toMillis(properties.certValidity.toLong())
    private val keyAlgorithm: String = properties.keyAlgorithm
    private val keySize: Int = properties.keySize
    private val signatureAlgorithm: String = properties.signatureAlgorithm

    private val sslDirectory: File = File(dataDirectory, SSL_DIR_NAME)

    init {
        if (!sslDirectory.exists()) {
            sslDirectory.mkdirs()
        }
    }

    fun generateWebCertificate(file: File) {
        val keyGen = KeyPairGenerator.getInstance(keyAlgorithm)
        keyGen.initialize(keySize, SecureRandom())
        val serverKeyPair = keyGen.generateKeyPair()

        val serverCertificate = getX509Certificate(serverKeyPair)

        writeKeyStore(file, serverCertificate, serverKeyPair, null)
    }

    fun generateVmCertificates() {
        val keyGen = KeyPairGenerator.getInstance(keyAlgorithm)
        keyGen.initialize(keySize, SecureRandom())
        val serverKeyPair = keyGen.generateKeyPair()
        val clientKeyPair = keyGen.generateKeyPair()

        val serverCertificate = getX509Certificate(serverKeyPair)
        val clientCertificate = getX509Certificate(clientKeyPair)

        writeKeyStore(getServerKeystore(), serverCertificate, serverKeyPair, clientCertificate)
        writeKeyStore(getAgentKeystore(), clientCertificate, clientKeyPair, serverCertificate)
    }

    fun addPostQuantumVmCertificates(): Boolean {
        val serverFile = getServerKeystore()
        val agentFile = getAgentKeystore()
        if (!serverFile.isFile || !agentFile.isFile) {
            return false
        }

        val serverStore = readKeyStore(serverFile)
        val agentStore = readKeyStore(agentFile)
        val changed = !serverStore.isKeyEntry(JvmGuardKeyManager.JVMGUARD_KEY_MLDSA) ||
            !agentStore.isKeyEntry(JvmGuardKeyManager.JVMGUARD_KEY_MLDSA) ||
            serverStore.getCertificate(JvmGuardKeyManager.JVMGUARD_MLDSA) == null ||
            agentStore.getCertificate(JvmGuardKeyManager.JVMGUARD_MLDSA) == null

        val createServerIdentity = !serverStore.isKeyEntry(JvmGuardKeyManager.JVMGUARD_KEY_MLDSA)
        val createAgentIdentity = !agentStore.isKeyEntry(JvmGuardKeyManager.JVMGUARD_KEY_MLDSA)
        val serverCertificate = ensurePostQuantumIdentity(serverStore)
        val agentCertificate = ensurePostQuantumIdentity(agentStore)
        // A newly generated identity supersedes a stale pin after an interrupted two-store upgrade.
        ensurePostQuantumPin(serverStore, agentCertificate, serverFile, createAgentIdentity)
        ensurePostQuantumPin(agentStore, serverCertificate, agentFile, createServerIdentity)

        if (changed) {
            writeKeyStore(serverFile, serverStore)
            writeKeyStore(agentFile, agentStore)
        }
        return changed
    }

    fun getServerKeystore(): File {
        return getFile(JvmGuardKeyManager.SERVER_STORE)
    }

    fun getAgentKeystore(): File {
        return getFile(JvmGuardKeyManager.AGENT_STORE)
    }

    fun getFile(fileName: String): File {
        return File(sslDirectory, fileName)
    }

    private fun ensurePostQuantumIdentity(keyStore: KeyStore): X509Certificate {
        if (keyStore.isKeyEntry(JvmGuardKeyManager.JVMGUARD_KEY_MLDSA)) {
            keyStore.getKey(JvmGuardKeyManager.JVMGUARD_KEY_MLDSA, JvmGuardKeyManager.JVMGUARD.toCharArray()) as? PrivateKey
                ?: throw KeyStoreException("Missing ML-DSA private key")
            val chain = keyStore.getCertificateChain(JvmGuardKeyManager.JVMGUARD_KEY_MLDSA)
                ?: throw KeyStoreException("Missing ML-DSA certificate chain")
            return chain[0] as X509Certificate
        }

        val keyPair = KeyPairGenerator.getInstance(JvmGuardKeyManager.ML_DSA_ALGORITHM).generateKeyPair()
        val certificate = getX509Certificate(keyPair, JvmGuardKeyManager.ML_DSA_ALGORITHM)
        keyStore.setKeyEntry(
            JvmGuardKeyManager.JVMGUARD_KEY_MLDSA,
            keyPair.private,
            JvmGuardKeyManager.JVMGUARD.toCharArray(),
            arrayOf<Certificate>(certificate),
        )
        return certificate
    }

    private fun ensurePostQuantumPin(keyStore: KeyStore, certificate: X509Certificate, file: File, replaceMismatch: Boolean) {
        val existing = keyStore.getCertificate(JvmGuardKeyManager.JVMGUARD_MLDSA)
        if (existing == null || existing != certificate && replaceMismatch) {
            keyStore.setCertificateEntry(JvmGuardKeyManager.JVMGUARD_MLDSA, certificate)
        } else if (existing != certificate) {
            throw KeyStoreException("Mismatched ML-DSA certificate pin in ${file.name}")
        }
    }

    private fun readKeyStore(file: File): KeyStore {
        val keyStore = KeyStore.getInstance("jks")
        FileInputStream(file).use { input ->
            keyStore.load(input, JvmGuardKeyManager.JVMGUARD.toCharArray())
        }
        return keyStore
    }

    private fun writeKeyStore(file: File, keyCert: X509Certificate, keyPair: KeyPair, trustedCert: X509Certificate?) {
        val keyStore = KeyStore.getInstance("jks")
        keyStore.load(null, null)
        keyStore.setKeyEntry(JvmGuardKeyManager.JVMGUARD_KEY, keyPair.private, JvmGuardKeyManager.JVMGUARD.toCharArray(), arrayOf<Certificate>(keyCert))
        if (trustedCert != null) {
            keyStore.setCertificateEntry(JvmGuardKeyManager.JVMGUARD, trustedCert)
        }
        writeKeyStore(file, keyStore)
    }

    private fun writeKeyStore(file: File, keyStore: KeyStore) {
        val path = file.toPath()
        val temporary = Files.createTempFile(path.parent, ".${file.name}.", ".tmp")
        try {
            if (Files.exists(path)) {
                Files.copy(path, temporary, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES)
            }
            FileOutputStream(temporary.toFile()).use { out ->
                keyStore.store(out, JvmGuardKeyManager.JVMGUARD.toCharArray())
            }
            try {
                Files.move(temporary, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            Files.deleteIfExists(temporary)
        }
    }

    private fun getX509Certificate(keyPair: KeyPair, signatureAlgorithm: String = this.signatureAlgorithm): X509Certificate {
        val startDate = Instant.now()
        val certificateBuilder = X509v3CertificateBuilder(
            X500Name("CN=" + JvmGuardKeyManager.JVMGUARD),
            BigInteger.valueOf(startDate.toEpochMilli()),
            Date.from(startDate.minusMillis(pastValidity)),
            Date.from(startDate.plusMillis(validity)),
            X500Name("CN=" + JvmGuardKeyManager.JVMGUARD),
            SubjectPublicKeyInfo.getInstance(keyPair.public.encoded),
        )

        val certificateHolder = certificateBuilder.build(JcaContentSignerBuilder(signatureAlgorithm).build(keyPair.private))

        return CertificateFactory.getInstance("X.509")
            .generateCertificate(ByteArrayInputStream(certificateHolder.encoded)) as X509Certificate
    }

    companion object {
        private const val SSL_DIR_NAME = "ssl"
    }
}
