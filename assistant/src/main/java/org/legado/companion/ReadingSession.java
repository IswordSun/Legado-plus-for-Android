package org.legado.companion;

import android.content.Context;
import android.net.Network;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/** One QR session on a single I/O queue. Input and reading have disjoint messages and AAD. */
final class ReadingSession {
    private final Pairing pair;
    private Network network;
    private int sequence;
    private boolean connected;
    boolean shelfAvailable, loginAvailable;
    String host, target, source, revision;

    ReadingSession(Pairing pair) {
        if (pair.key == null) throw new IllegalArgumentException();
        this.pair = pair;
    }

    void connect(Context context) throws Exception {
        if (sequence != 0) throw new IllegalStateException();
        if (!Browser.LAB) network = Portal.wifi(context, pair.ip);
        JSONObject reply = request("start", null);
        connected = true;
        if (pair.input) {
            loginAvailable = Boolean.TRUE.equals(reply.opt("login"));
            if (reply.length() != (loginAvailable ? 5 : 4) || !(reply.get("source") instanceof String) ||
                    !(reply.get("revision") instanceof String)) throw new IOException();
            source = reply.getString("source");
            revision = reply.getString("revision");
            InputForm.checkSource(source, revision);
            return;
        }
        host = reply.getString("host");
        target = Browser.webTarget(Pairing.checkTarget(reply.getString("url"), host, Browser.LAB));
        shelfAvailable = reply.optInt("shelfVersion") == 1 && (Browser.LAB ||
                "fanqienovel.com".equals(host) || "www.fanqienovel.com".equals(host));
    }

    void send(String title, String text) throws Exception {
        if (pair.input || !connected) throw new IllegalStateException();
        request("chapter", new JSONObject().put("title", title).put("text", text));
    }

    void ping() throws Exception {
        if (pair.input || !connected) throw new IllegalStateException();
        request("ping", null);
    }

    void share(org.json.JSONArray books) throws Exception {
        if (!connected || pair.input || !shelfAvailable || books.length()<1 || books.length()>8)
            throw new IllegalStateException();
        connected=false;
        request("shelf", new JSONObject().put("books",books));
    }

    String submit(byte[] sealed) throws Exception {
        if (!pair.input || !connected || sequence != 1) throw new IllegalStateException();
        connected = false; // Never retry or send a stop after the one-shot fill.
        sequence++;
        JSONObject reply = exchange(sealed);
        if (reply.length() != (loginAvailable ? 3 : 2)) throw new IOException();
        return loginAvailable ? reply.getString("result") : "filled";
    }

    void close() {
        try {
            if (connected) request("stop", null);
        } catch (Exception ignored) {
            // The Kindle also expires abandoned pairings.
        } finally {
            connected = false;
            Arrays.fill(pair.key, (byte)0);
        }
    }

    private JSONObject request(String op, JSONObject content) throws Exception {
        JSONObject message = content == null ? new JSONObject() : content;
        message.put("op", op).put("seq", ++sequence);
        byte[] payload = message.toString().getBytes(StandardCharsets.UTF_8);
        if (payload.length + 28 > 100 * 1024) throw new IOException();
        return exchange(ReadingFrame.request(pair, payload, payload.length));
    }

    private JSONObject exchange(byte[] data) throws Exception {
        URL url = new URL(pair.endpoint + (pair.input ? "/input" : "/reading"));
        HttpURLConnection http = (HttpURLConnection) (network == null ?
                url.openConnection(Proxy.NO_PROXY) : network.openConnection(url, Proxy.NO_PROXY));
        try {
            http.setRequestMethod("POST");
            http.setConnectTimeout(4000);
            http.setReadTimeout(loginAvailable && sequence == 2 ? 35000 : 6000);
            http.setUseCaches(false);
            http.setInstanceFollowRedirects(false);
            http.setRequestProperty("Origin", pair.endpoint);
            if (pair.input && sequence == 1) http.setRequestProperty("X-Kindle-Login", "1");
            http.setRequestProperty("Content-Type", "application/octet-stream");
            http.setDoOutput(true);
            http.setFixedLengthStreamingMode(data.length);
            try (OutputStream out = http.getOutputStream()) {
                out.write(data);
            }
            if (http.getResponseCode() != 200) throw new IOException();
            ByteArrayOutputStream reply = new ByteArrayOutputStream();
            try (InputStream in = http.getInputStream()) {
                byte[] buf = new byte[1024];
                for (int n; (n = in.read(buf)) != -1;) {
                    if (reply.size() + n > 8192) throw new IOException();
                    reply.write(buf, 0, n);
                }
            }
            byte[] plain = ReadingFrame.response(pair, reply.toByteArray());
            JSONObject result = new JSONObject(new String(plain, StandardCharsets.UTF_8));
            if (!Boolean.TRUE.equals(result.get("ok")) || !Integer.valueOf(sequence).equals(result.get("seq")))
                throw new IOException();
            return result;
        } finally {
            http.disconnect();
        }
    }
}

/** The QR secret never travels over HTTP. Opposite directions have different authenticated data. */
final class ReadingFrame {
    private static final SecureRandom RANDOM = new SecureRandom();

    static byte[] request(Pairing pair, byte[] plain, int length) throws GeneralSecurityException {
        byte[] iv = new byte[12];
        RANDOM.nextBytes(iv);
        Cipher aes = Cipher.getInstance("AES/GCM/NoPadding");
        aes.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(pair.key, "AES"), new GCMParameterSpec(128, iv));
        aes.updateAAD((pair.input ? "kl-input-request-v1" : "kl-reading-request-v1").getBytes(StandardCharsets.UTF_8));
        byte[] bytes = Arrays.copyOf(iv, iv.length + aes.getOutputSize(length));
        aes.doFinal(plain, 0, length, bytes, iv.length);
        return bytes;
    }

    static byte[] response(Pairing pair, byte[] bytes) throws GeneralSecurityException {
        if (bytes.length < 28) throw new GeneralSecurityException();
        Cipher aes = Cipher.getInstance("AES/GCM/NoPadding");
        aes.init(Cipher.DECRYPT_MODE, new SecretKeySpec(pair.key, "AES"), new GCMParameterSpec(128, bytes, 0, 12));
        aes.updateAAD((pair.input ? "kl-input-response-v1" : "kl-reading-response-v1").getBytes(StandardCharsets.UTF_8));
        return aes.doFinal(bytes, 12, bytes.length - 12);
    }
}
