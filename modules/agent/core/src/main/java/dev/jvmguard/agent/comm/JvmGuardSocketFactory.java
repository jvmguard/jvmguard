package dev.jvmguard.agent.comm;

import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

public class JvmGuardSocketFactory extends SSLSocketFactory {
    private final SSLSocketFactory delegate;
    private final AtomicBoolean mlDsaDisabled;

    JvmGuardSocketFactory(SSLSocketFactory delegate, boolean mlDsaAvailable) {
        this.delegate = delegate;
        mlDsaDisabled = new AtomicBoolean(!mlDsaAvailable);
    }

    public boolean disableMlDsaForRetry() {
        return !mlDsaDisabled.getAndSet(true);
    }

    @Override
    public String[] getDefaultCipherSuites() {
        return delegate.getDefaultCipherSuites();
    }

    @Override
    public String[] getSupportedCipherSuites() {
        return delegate.getSupportedCipherSuites();
    }

    @Override
    public Socket createSocket() throws IOException {
        return configure(delegate.createSocket());
    }

    @Override
    public Socket createSocket(String host, int port) throws IOException {
        return configure(delegate.createSocket(host, port));
    }

    @Override
    public Socket createSocket(String host, int port, InetAddress localHost, int localPort) throws IOException {
        return configure(delegate.createSocket(host, port, localHost, localPort));
    }

    @Override
    public Socket createSocket(InetAddress host, int port) throws IOException {
        return configure(delegate.createSocket(host, port));
    }

    @Override
    public Socket createSocket(InetAddress address, int port, InetAddress localAddress, int localPort) throws IOException {
        return configure(delegate.createSocket(address, port, localAddress, localPort));
    }

    @Override
    public Socket createSocket(Socket socket, String host, int port, boolean autoClose) throws IOException {
        return configure(delegate.createSocket(socket, host, port, autoClose));
    }

    private Socket configure(Socket socket) throws IOException {
        if (mlDsaDisabled.get() && socket instanceof SSLSocket) {
            SSLParameters parameters = ((SSLSocket)socket).getSSLParameters();
            try {
                Method getter = SSLParameters.class.getMethod("getSignatureSchemes");
                String[] signatureSchemes = (String[])getter.invoke(parameters);
                if (signatureSchemes != null) {
                    List<String> filtered = new ArrayList<>(signatureSchemes.length);
                    for (String scheme : signatureSchemes) {
                        if (!scheme.toLowerCase(Locale.ROOT).startsWith("mldsa")) {
                            filtered.add(scheme);
                        }
                    }
                    if (filtered.size() != signatureSchemes.length) {
                        Method setter = SSLParameters.class.getMethod("setSignatureSchemes", String[].class);
                        setter.invoke(parameters, (Object)filtered.toArray(new String[0]));
                        ((SSLSocket)socket).setSSLParameters(parameters);
                    }
                }
            } catch (NoSuchMethodException ignored) {
                // Signature scheme configuration is not available on older JDKs.
            } catch (IllegalAccessException | InvocationTargetException e) {
                throw new IOException("Could not disable ML-DSA for this TLS connection", e);
            }
        }
        return socket;
    }
}
