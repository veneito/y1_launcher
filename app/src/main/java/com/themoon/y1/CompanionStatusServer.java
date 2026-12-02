package com.themoon.y1;

import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.BatteryManager;
import android.os.Build;
import android.util.Log;

import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.util.Locale;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManagerFactory;

final class CompanionStatusServer extends Thread {
    private static final int PORT = 8443;
    private final Context context;
    private final File mediaRoot;
    private final InetAddress address;
    private boolean stopped;
    private SSLServerSocket listener;
    private SSLSocket activeClient;

    CompanionStatusServer(Context context, File mediaRoot, InetAddress address) {
        super("Y1 companion status");
        this.context = context;
        this.mediaRoot = mediaRoot;
        this.address = address;
    }

    @Override
    public void run() {
        File pairing = new File(context.getFilesDir(), "companion-pairing");
        File identity = new File(pairing, "device.p12");
        File approvedClient = new File(pairing, "client.cer");
        if (!identity.isFile() || !approvedClient.isFile()) return;

        try {
            // Provisioned inside app-private storage. The P12 password provides format compatibility.
            char[] password = "y1companion".toCharArray();
            KeyStore keys = KeyStore.getInstance("PKCS12");
            try (InputStream input = new FileInputStream(identity)) {
                keys.load(input, password);
            }
            Certificate deviceCertificate = keys.getCertificate("device");
            if (!keys.isKeyEntry("device") || deviceCertificate == null || keys.size() != 1) {
                throw new IOException("Invalid companion device identity");
            }
            StringBuilder id = new StringBuilder(64);
            for (byte value : MessageDigest.getInstance("SHA-256").digest(deviceCertificate.getEncoded())) {
                id.append(String.format(Locale.US, "%02x", value & 0xff));
            }

            KeyStore trust = KeyStore.getInstance(KeyStore.getDefaultType());
            trust.load(null, null);
            Certificate companionCertificate;
            try (InputStream input = new FileInputStream(approvedClient)) {
                companionCertificate = CertificateFactory.getInstance("X.509")
                        .generateCertificate(input);
            }
            trust.setCertificateEntry("companion", companionCertificate);
            KeyManagerFactory keyManagers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            keyManagers.init(keys, password);
            TrustManagerFactory trustManagers = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            trustManagers.init(trust);
            SSLContext tls = SSLContext.getInstance("TLS", org.conscrypt.Conscrypt.newProvider());
            tls.init(keyManagers.getKeyManagers(), trustManagers.getTrustManagers(), null);

            try (SSLServerSocket server = (SSLServerSocket) tls.getServerSocketFactory()
                    .createServerSocket(PORT, 4, address)) {
                server.setEnabledProtocols(new String[]{"TLSv1.2"});
                server.setNeedClientAuth(true);
                synchronized (this) {
                    if (stopped) return;
                    listener = server;
                }
                while (true) {
                    try (SSLSocket client = (SSLSocket) server.accept()) {
                        synchronized (this) {
                            if (stopped) return;
                            activeClient = client;
                        }
                        try {
                            client.setSoTimeout(3000);
                            client.startHandshake();
                            if (companionCertificate.equals(client.getSession().getPeerCertificates()[0])) {
                                respond(client, id.toString());
                            }
                        } catch (IOException | org.json.JSONException e) {
                            // Failed handshakes and dropped clients are local to this connection.
                        } finally {
                            synchronized (this) {
                                activeClient = null;
                            }
                        }
                    }
                }
            }
        } catch (Exception e) {
            synchronized (this) {
                if (!stopped) Log.w("Y1Companion", "Companion status listener unavailable", e);
            }
        } finally {
            synchronized (this) {
                listener = null;
            }
        }
    }

    synchronized void stopServer() {
        stopped = true;
        try {
            if (listener != null) listener.close();
        } catch (IOException ignored) {}
        try {
            if (activeClient != null) activeClient.close();
        } catch (IOException ignored) {}
    }

    private void respond(SSLSocket client, String deviceId) throws IOException, org.json.JSONException {
        InputStream input = new BufferedInputStream(client.getInputStream());
        StringBuilder line = new StringBuilder();
        boolean requestLine = true;
        long deadline = android.os.SystemClock.elapsedRealtime() + 3000;
        for (int bytes = 0; bytes < 4096 && android.os.SystemClock.elapsedRealtime() < deadline; bytes++) {
            int next = input.read();
            if (next == -1) return;
            if (next == '\r') continue;
            if (next != '\n') {
                line.append((char) next);
                continue;
            }
            if (!requestLine && line.length() == 0) {
                writeStatus(client, deviceId);
                return;
            }
            if (requestLine) {
                requestLine = false;
                if (!"GET /v1/status HTTP/1.1".contentEquals(line)) {
                    client.getOutputStream().write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                            .getBytes("US-ASCII"));
                    return;
                }
            }
            line.setLength(0);
        }
    }

    private void writeStatus(SSLSocket client, String deviceId) throws IOException, org.json.JSONException {
        Intent battery = context.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        int level = battery == null ? -1 : battery.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
        int scale = battery == null ? -1 : battery.getIntExtra(BatteryManager.EXTRA_SCALE, -1);
        JSONObject status = new JSONObject();
        status.put("apiVersion", 1);
        status.put("deviceId", deviceId);
        status.put("firmware", Build.DISPLAY);
        status.put("launcherVersion", BuildConfig.VERSION_NAME);
        status.put("availableBytes", mediaRoot.getUsableSpace());
        status.put("batteryPercent", level >= 0 && scale > 0 ? 100 * level / scale : JSONObject.NULL);
        status.put("pluggedIn", battery == null ? JSONObject.NULL
                : battery.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0);
        byte[] body = status.toString().getBytes("UTF-8");
        OutputStream output = client.getOutputStream();
        output.write(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nCache-Control: no-store\r\n"
                + "Connection: close\r\nContent-Length: " + body.length + "\r\n\r\n").getBytes("US-ASCII"));
        output.write(body);
        output.flush();
    }
}

