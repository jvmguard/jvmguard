package dev.jvmguard.agent.comm;

import dev.jvmguard.agent.AgentProperties;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509ExtendedKeyManager;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.net.Socket;
import java.security.*;
import java.security.cert.Certificate;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;

import static dev.jvmguard.agent.util.Util.JAVA_MAJOR_VERSION;

public class JvmGuardKeyManager extends X509ExtendedKeyManager {
    private static final String PROTOCOL = getProtocol();
    private static final String PROVIDER = AgentProperties.getProperty("sslProvider");

    public static final String JVMGUARD = "jvmguard";
    public static final String JVMGUARD_KEY = "jvmguard_key";
    public static final String ML_DSA_SUFFIX = "_mldsa";
    public static final String JVMGUARD_MLDSA = JVMGUARD + ML_DSA_SUFFIX;
    public static final String JVMGUARD_KEY_MLDSA = JVMGUARD_KEY + ML_DSA_SUFFIX;
    public static final String ML_DSA_ALGORITHM = "ML-DSA-87";
    public static final String AGENT_STORE = "agent.ks";
    public static final String SERVER_STORE = "server.ks";
    private final X509Certificate[] certificates;
    private final PrivateKey privateKey;
    private final X509Certificate[] mlDsaCertificates;
    private final PrivateKey mlDsaPrivateKey;

    JvmGuardKeyManager(KeyStore keyStore) throws KeyStoreException, IOException, CertificateException, NoSuchAlgorithmException, UnrecoverableKeyException {
        certificates = getCertificates(keyStore, JVMGUARD_KEY);
        privateKey = (PrivateKey)keyStore.getKey(JVMGUARD_KEY, JVMGUARD.toCharArray());

        X509Certificate[] postQuantumCertificates = null;
        PrivateKey postQuantumPrivateKey = null;
        if (keyStore.isKeyEntry(JVMGUARD_KEY_MLDSA)) {
            try {
                PrivateKey candidate = (PrivateKey)keyStore.getKey(JVMGUARD_KEY_MLDSA, JVMGUARD.toCharArray());
                if (candidate != null && "ML-DSA".equals(candidate.getAlgorithm())) {
                    postQuantumCertificates = getCertificates(keyStore, JVMGUARD_KEY_MLDSA);
                    postQuantumPrivateKey = candidate;
                }
                // Older JDKs may return an opaque PKCS#8 key with the algorithm OID instead.
            } catch (NoSuchAlgorithmException ignored) {
                // The optional ML-DSA identity is unavailable on this runtime.
            }
        }
        mlDsaCertificates = postQuantumCertificates;
        mlDsaPrivateKey = postQuantumPrivateKey;
    }

    public static SSLContext getContext(File keyStoreFile) throws IOException, KeyStoreException, CertificateException, NoSuchAlgorithmException, UnrecoverableKeyException, KeyManagementException, NoSuchProviderException {
        KeyStore keyStore = readKeyStore(keyStoreFile);
        return createContext(new JvmGuardKeyManager(keyStore), new JvmGuardTrustManager(keyStore));
    }

    public static JvmGuardSocketFactory getSocketFactory(File keyStoreFile) throws IOException, KeyStoreException, CertificateException, NoSuchAlgorithmException, UnrecoverableKeyException, KeyManagementException, NoSuchProviderException {
        KeyStore keyStore = readKeyStore(keyStoreFile);
        JvmGuardKeyManager keyManager = new JvmGuardKeyManager(keyStore);
        JvmGuardTrustManager trustManager = new JvmGuardTrustManager(keyStore);
        SSLContext context = createContext(keyManager, trustManager);
        boolean mlDsaAvailable = keyManager.hasMlDsaIdentity() && trustManager.hasMlDsaCertificate();
        return new JvmGuardSocketFactory(context.getSocketFactory(), mlDsaAvailable);
    }

    private static KeyStore readKeyStore(File keyStoreFile) throws IOException, KeyStoreException, CertificateException, NoSuchAlgorithmException {
        KeyStore keyStore = KeyStore.getInstance("jks");
        try (FileInputStream in = new FileInputStream(keyStoreFile)) {
            keyStore.load(in, JVMGUARD.toCharArray());
        }
        return keyStore;
    }

    private static SSLContext createContext(JvmGuardKeyManager keyManager, JvmGuardTrustManager trustManager) throws NoSuchAlgorithmException, NoSuchProviderException, KeyManagementException {
        SSLContext context = PROVIDER != null && !PROVIDER.isEmpty() ? SSLContext.getInstance(PROTOCOL, PROVIDER) : SSLContext.getInstance(PROTOCOL);
        context.init(new JvmGuardKeyManager[] {keyManager}, new TrustManager[] {trustManager}, null);
        return context;
    }

    private static String getProtocol() {
        String configured = AgentProperties.getProperty("sslProtocol");
        return configured != null ? configured : getDefaultProtocol();
    }

    private static String getDefaultProtocol() {
        if (JAVA_MAJOR_VERSION < 8) {
            return "TLSv1";
        }
        try {
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(null, null, null);
            for (String protocol : context.getSupportedSSLParameters().getProtocols()) {
                if ("TLSv1.3".equals(protocol)) {
                    return "TLS";
                }
            }
        } catch (NoSuchAlgorithmException | KeyManagementException ignored) {
        }
        return "TLSv1.2";
    }

    private static X509Certificate[] getCertificates(KeyStore keyStore, String alias) throws KeyStoreException {
        Certificate[] chain = keyStore.getCertificateChain(alias);
        if (chain == null) {
            throw new KeyStoreException("Missing certificate chain for " + alias);
        }
        X509Certificate[] certificates = new X509Certificate[chain.length];
        for (int i = 0; i < chain.length; i++) {
            certificates[i] = (X509Certificate)chain[i];
        }
        return certificates;
    }

    private static boolean isMlDsa(String keyType) {
        return keyType != null && keyType.regionMatches(true, 0, "ML-DSA", 0, "ML-DSA".length());
    }

    private String chooseAlias(String[] keyTypes) {
        if (keyTypes != null) {
            for (String keyType : keyTypes) {
                if (isMlDsa(keyType)) {
                    if (mlDsaPrivateKey != null && mlDsaCertificates != null) {
                        return JVMGUARD_KEY_MLDSA;
                    }
                } else if (privateKey != null) {
                    return JVMGUARD_KEY;
                }
            }
        }
        return null;
    }

    private String[] getAliases(String keyType) {
        String alias = chooseAlias(new String[] {keyType});
        return alias == null ? null : new String[] {alias};
    }

    @Override
    public String[] getClientAliases(String keyType, Principal[] issuers) {
        return getAliases(keyType);
    }

    @Override
    public String chooseClientAlias(String[] keyType, Principal[] issuers, Socket socket) {
        return chooseAlias(keyType);
    }

    @Override
    public String[] getServerAliases(String keyType, Principal[] issuers) {
        return getAliases(keyType);
    }

    @Override
    public String chooseServerAlias(String keyType, Principal[] issuers, Socket socket) {
        return chooseAlias(new String[] {keyType});
    }

    boolean hasMlDsaIdentity() {
        return mlDsaPrivateKey != null && mlDsaCertificates != null;
    }

    @Override
    public X509Certificate[] getCertificateChain(String alias) {
        if (JVMGUARD_KEY.equals(alias)) {
            return certificates;
        } else if (JVMGUARD_KEY_MLDSA.equals(alias)) {
            return mlDsaCertificates;
        }
        return null;
    }

    @Override
    public PrivateKey getPrivateKey(String alias) {
        if (JVMGUARD_KEY.equals(alias)) {
            return privateKey;
        } else if (JVMGUARD_KEY_MLDSA.equals(alias)) {
            return mlDsaPrivateKey;
        }
        return null;
    }
}
