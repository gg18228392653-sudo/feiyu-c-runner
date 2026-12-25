package com.dayu.crunner;

import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.os.Process;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructPollfd;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Proxy;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.util.Collection;
import java.util.UUID;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLException;
import javax.net.ssl.TrustManagerFactory;

final class NativeHttps implements AutoCloseable {
    private static final int MAGIC = 0x46485931;
    private static final int ARGUMENT = -1;
    private static final int TLS = -3;
    private static final int TIMEOUT = -4;
    private static final int NETWORK = -5;
    private static final int LIMIT = -6;
    private static final int MAX_REQUEST_BODY = 4 * 1024 * 1024;
    private static final int MAX_RESPONSE_BODY = 16 * 1024 * 1024;
    private static final int MAX_TIMEOUT_MS = 120_000;
    private static final ScheduledThreadPoolExecutor DEADLINES = new ScheduledThreadPoolExecutor(2, task -> {
        Thread thread = new Thread(task, "C HTTPS cancellation");
        thread.setDaemon(true);
        return thread;
    });

    static {
        DEADLINES.setRemoveOnCancelPolicy(true);
    }

    final String socketName = "crunner-https-" + UUID.randomUUID();
    private final LocalServerSocket server;
    private boolean closed;
    private LocalSocket client;
    private HttpsURLConnection connection;

    NativeHttps() throws IOException {
        server = new LocalServerSocket(socketName);
        Thread thread = new Thread(this::serve, "C HTTPS bridge");
        thread.setDaemon(true);
        thread.start();
    }

    private synchronized boolean attach(LocalSocket socket) {
        if (closed) return false;
        client = socket;
        return true;
    }

    private synchronized boolean attach(HttpsURLConnection value) {
        if (closed) return false;
        connection = value;
        return true;
    }

    @Override public void close() {
        LocalSocket socket;
        HttpsURLConnection active;
        synchronized (this) {
            if (closed) return;
            closed = true;
            socket = client;
            active = connection;
        }
        if (socket != null) closeSocket(socket);
        try { Os.shutdown(server.getFileDescriptor(), OsConstants.SHUT_RDWR); }
        catch (ErrnoException ignored) {}
        try { server.close(); } catch (IOException ignored) {}
        if (active != null) DEADLINES.execute(active::disconnect);
    }

    private static void closeSocket(LocalSocket socket) {
        try { socket.shutdownInput(); } catch (IOException ignored) {}
        try { socket.shutdownOutput(); } catch (IOException ignored) {}
        try { socket.close(); } catch (IOException ignored) {}
    }

    private static boolean peerClosed(LocalSocket socket) {
        StructPollfd descriptor = new StructPollfd();
        descriptor.fd = socket.getFileDescriptor();
        if (descriptor.fd == null) return true;
        try {
            return Os.poll(new StructPollfd[] {descriptor}, 0) > 0 && descriptor.revents != 0;
        } catch (ErrnoException ignored) {
            return false;
        }
    }

    private void serve() {
        try {
            for (;;) {
                try (LocalSocket socket = server.accept()) {
                    if (!attach(socket)) return;
                    if (socket.getPeerCredentials().getUid() != Process.myUid()) continue;
                    socket.setSoTimeout(5_000);
                    transfer(socket);
                } catch (IOException ignored) {
                    synchronized (this) {
                        if (closed || client == null) return;
                    }
                } finally {
                    synchronized (this) { client = null; }
                }
            }
        } finally {
            close();
        }
    }

    private void transfer(LocalSocket socket) throws IOException {
        DataInputStream input = new DataInputStream(socket.getInputStream());
        DataOutputStream output = new DataOutputStream(socket.getOutputStream());
        HttpsURLConnection active = null;
        ScheduledFuture<?> timeout = null;
        ScheduledFuture<?> peerMonitor = null;
        try {
            if (input.readInt() != MAGIC) throw new IllegalArgumentException();
            String url = readText(input, 4_096);
            int method = input.readInt();
            int timeoutMs = input.readInt();
            URI address = URI.create(url);
            if (!"https".equalsIgnoreCase(address.getScheme()) || address.getHost() == null ||
                    address.getUserInfo() != null || address.getFragment() != null ||
                    (method != 1 && method != 2) || timeoutMs < 1 || timeoutMs > MAX_TIMEOUT_MS) {
                throw new IllegalArgumentException();
            }
            active = (HttpsURLConnection) address.toURL().openConnection(Proxy.NO_PROXY);
            if (!attach(active)) return;
            active.setConnectTimeout(timeoutMs);
            active.setReadTimeout(timeoutMs);
            active.setInstanceFollowRedirects(false);
            active.setUseCaches(false);
            active.setRequestMethod(method == 1 ? "GET" : "POST");

            byte[] pem = readBytes(input, 131_072);
            if (pem.length != 0) setTrust(active, pem);
            int headerCount = readLength(input, 32);
            for (int index = 0; index < headerCount; index++) {
                String name = readText(input, 128);
                String value = readText(input, 8_192);
                if (!validHeader(name, value)) throw new IllegalArgumentException();
                active.addRequestProperty(name, value);
            }
            byte[] body = readBytes(input, MAX_REQUEST_BODY);
            if (method == 1 && body.length != 0) throw new IllegalArgumentException();

            HttpsURLConnection request = active;
            timeout = DEADLINES.schedule(() -> {
                closeSocket(socket);
                request.disconnect();
            }, timeoutMs, TimeUnit.MILLISECONDS);
            peerMonitor = DEADLINES.scheduleWithFixedDelay(() -> {
                if (peerClosed(socket)) request.disconnect();
            }, 250, 250, TimeUnit.MILLISECONDS);
            if (method == 2) {
                active.setDoOutput(true);
                active.setFixedLengthStreamingMode(body.length);
                try (OutputStream stream = active.getOutputStream()) { stream.write(body); }
            }
            int status = active.getResponseCode();
            if (status < 100 || status > 599) throw new IOException();
            output.writeInt(status);
            try (InputStream stream = status >= 400 ? active.getErrorStream() : active.getInputStream()) {
                if (stream != null) {
                    byte[] buffer = new byte[16_384];
                    int total = 0;
                    for (int length; (length = stream.read(buffer)) != -1;) {
                        if (length == 0) continue;
                        if ((total += length) > MAX_RESPONSE_BODY) {
                            output.writeInt(LIMIT);
                            return;
                        }
                        output.writeInt(length);
                        output.write(buffer, 0, length);
                    }
                }
            }
            output.writeInt(0);
        } catch (IllegalArgumentException error) {
            output.writeInt(ARGUMENT);
        } catch (SSLException | GeneralSecurityException error) {
            output.writeInt(TLS);
        } catch (SocketTimeoutException error) {
            output.writeInt(TIMEOUT);
        } catch (IOException | SecurityException error) {
            output.writeInt(NETWORK);
        } finally {
            if (timeout != null) timeout.cancel(false);
            if (peerMonitor != null) peerMonitor.cancel(false);
            if (active != null) active.disconnect();
            synchronized (this) { connection = null; }
        }
    }

    private static boolean validHeader(String name, String value) {
        if (name.isEmpty() || name.equalsIgnoreCase("Host") || name.equalsIgnoreCase("Connection") ||
                name.equalsIgnoreCase("Content-Length") || name.equalsIgnoreCase("Transfer-Encoding") ||
                name.equalsIgnoreCase("Upgrade") || name.equalsIgnoreCase("Proxy-Authorization")) return false;
        for (int index = 0; index < name.length(); index++) {
            char ch = name.charAt(index);
            if (!(ch >= 'A' && ch <= 'Z' || ch >= 'a' && ch <= 'z' || ch >= '0' && ch <= '9' ||
                    "!#$%&'*+-.^_`|~".indexOf(ch) >= 0)) return false;
        }
        for (int index = 0; index < value.length(); index++) {
            char ch = value.charAt(index);
            if ((ch < 32 && ch != '\t') || ch >= 127) return false;
        }
        return true;
    }

    private static int readLength(DataInputStream input, int maximum) throws IOException {
        int length = input.readInt();
        if (length < 0 || length > maximum) throw new IllegalArgumentException();
        return length;
    }

    private static byte[] readBytes(DataInputStream input, int maximum) throws IOException {
        byte[] bytes = new byte[readLength(input, maximum)];
        input.readFully(bytes);
        return bytes;
    }

    private static String readText(DataInputStream input, int maximum) throws IOException {
        return new String(readBytes(input, maximum), StandardCharsets.UTF_8);
    }

    private static void setTrust(HttpsURLConnection connection, byte[] pem)
            throws GeneralSecurityException, IOException {
        Collection<? extends Certificate> certificates = CertificateFactory.getInstance("X.509")
                .generateCertificates(new ByteArrayInputStream(pem));
        if (certificates.isEmpty()) throw new GeneralSecurityException();
        KeyStore trust = KeyStore.getInstance("PKCS12");
        trust.load(null, null);
        int index = 0;
        for (Certificate certificate : certificates) trust.setCertificateEntry("ca-" + index++, certificate);
        TrustManagerFactory factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        factory.init(trust);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, factory.getTrustManagers(), null);
        connection.setSSLSocketFactory(context.getSocketFactory());
    }
}
