package dev.jvmguard.agent.comm;

import javax.net.ssl.X509TrustManager;
import java.io.IOException;
import java.security.KeyStore;
import java.security.KeyStoreException;
import java.security.NoSuchAlgorithmException;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;

public class JvmGuardTrustManager implements X509TrustManager {
    final X509Certificate certificate;
    final X509Certificate mlDsaCertificate;

    JvmGuardTrustManager(KeyStore keyStore) throws KeyStoreException, IOException, CertificateException, NoSuchAlgorithmException {
        certificate = (X509Certificate)keyStore.getCertificate(JvmGuardKeyManager.JVMGUARD);
        mlDsaCertificate = (X509Certificate)keyStore.getCertificate(JvmGuardKeyManager.JVMGUARD_MLDSA);
    }

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException {
        checkCertificate(chain);
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
        checkCertificate(chain);
    }

    private void checkCertificate(X509Certificate[] chain) throws CertificateException {
        if (chain == null || chain.length == 0 || !chain[0].equals(certificate) && !chain[0].equals(mlDsaCertificate)) {
            throw new CertificateException("unknown certificate");
        }
    }

    boolean hasMlDsaCertificate() {
        return mlDsaCertificate != null;
    }

    @Override
    public X509Certificate[] getAcceptedIssuers() {
        return new X509Certificate[0];
    }
}
