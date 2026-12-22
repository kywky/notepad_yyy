package com.kywky.notepadyyy;

import android.util.Base64;
import com.getcapacitor.JSObject;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.MessageDigest;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;

/**
 * HTTP(S) text sources: fetch a log file or text endpoint, with
 * Range-based incremental tail reads for follow mode. Basic-auth
 * credentials arrive Keystore-encrypted and are never stored plain.
 */
final class RemoteFiles {

    private static final long MAX_FILE_BYTES = 50L * 1024 * 1024;
    private static final long MAX_TAIL_BYTES = 8L * 1024 * 1024;
    private static final int TIMEOUT_MS = 15000;

    private RemoteFiles() {}

    /* ---------------- HTTP ---------------- */

    static JSObject httpRead(String urlString, String authEncrypted) throws Exception {
        HttpURLConnection conn = openHttp(urlString, -1, authEncrypted);
        try {
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) {
                throw new Exception("HTTP " + code + "，无法打开该地址。");
            }
            String contentType = conn.getContentType();
            if (contentType != null && contentType.toLowerCase().contains("text/html")) {
                throw new Exception("该地址返回的是网页而不是文本文件，请填日志文件的直达地址。");
            }
            long length = conn.getContentLengthLong();
            if (length > MAX_FILE_BYTES) {
                conn.disconnect();
                return httpReadTailWindow(urlString, authEncrypted, length);
            }
            byte[] bytes = readCapped(conn.getInputStream(), MAX_FILE_BYTES);
            TextFileCodec.DecodedText decoded = TextFileCodec.decode(bytes);
            JSObject ret = new JSObject();
            ret.put("name", nameFromUrl(urlString));
            ret.put("content", decoded.text);
            ret.put("encoding", decoded.encoding);
            ret.put("uri", urlString);
            ret.put("size", bytes.length);
            ret.put("revision", revisionOf(bytes));
            return ret;
        } finally {
            conn.disconnect();
        }
    }

    private static JSObject httpReadTailWindow(String urlString, String authEncrypted, long totalSize)
        throws Exception {
        long window = 5L * 1024 * 1024;
        HttpURLConnection conn = openHttp(urlString, totalSize - window, authEncrypted);
        try {
            if (conn.getResponseCode() != 206) {
                throw new Exception("文件超过 50 MiB 且服务器不支持分段读取，无法打开。");
            }
            byte[] bytes = readCapped(conn.getInputStream(), window + 1024);
            TextFileCodec.DecodedText decoded = TextFileCodec.decode(dropPartialFirstLine(bytes));
            JSObject ret = new JSObject();
            ret.put("name", nameFromUrl(urlString));
            ret.put("content", decoded.text);
            ret.put("encoding", decoded.encoding);
            ret.put("uri", urlString);
            ret.put("size", totalSize);
            ret.put("truncatedHead", true);
            return ret;
        } finally {
            conn.disconnect();
        }
    }

    static byte[] dropPartialFirstLine(byte[] bytes) {
        for (int i = 0; i < Math.min(bytes.length, 65536); i++) {
            if (bytes[i] == '\n') {
                byte[] rest = new byte[bytes.length - i - 1];
                System.arraycopy(bytes, i + 1, rest, 0, rest.length);
                return rest;
            }
        }
        return bytes;
    }

    static JSObject httpTail(String urlString, long offset, String encoding, String authEncrypted)
        throws Exception {
        HttpURLConnection conn = openHttp(urlString, offset, authEncrypted);
        try {
            int code = conn.getResponseCode();
            JSObject ret = new JSObject();
            if (code == 416) {
                ret.put("reset", true);
                ret.put("content", "");
                ret.put("offset", 0);
                return ret;
            }
            if (code == 200) {
                // Server ignored the Range header; treat as a reset so the
                // caller reloads instead of appending a duplicate copy.
                byte[] bytes = readCapped(conn.getInputStream(), MAX_FILE_BYTES);
                if (bytes.length == offset) {
                    ret.put("reset", false);
                    ret.put("content", "");
                    ret.put("offset", offset);
                    ret.put("size", bytes.length);
                    return ret;
                }
                ret.put("reset", true);
                ret.put("content", "");
                ret.put("offset", 0);
                ret.put("size", bytes.length);
                return ret;
            }
            if (code != 206) {
                throw new Exception("HTTP " + code + "，跟随读取失败。");
            }
            byte[] appended = readUpTo(conn.getInputStream(), MAX_TAIL_BYTES);
            int holdBack = TextFileCodec.incompleteTailBytes(appended, encoding);
            int usable = appended.length - holdBack;
            byte[] usableBytes = new byte[usable];
            System.arraycopy(appended, 0, usableBytes, 0, usable);
            ret.put("reset", false);
            ret.put("content", TextFileCodec.decodeTail(usableBytes, encoding));
            ret.put("offset", offset + usable);
            ret.put("size", offset + appended.length);
            return ret;
        } finally {
            conn.disconnect();
        }
    }

    private static HttpURLConnection openHttp(String urlString, long rangeFrom, String authEncrypted)
        throws Exception {
        URL url = new URL(urlString);
        if (!"http".equals(url.getProtocol()) && !"https".equals(url.getProtocol())) {
            throw new Exception("只支持 http:// 或 https:// 地址。");
        }
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setConnectTimeout(TIMEOUT_MS);
        conn.setReadTimeout(TIMEOUT_MS);
        conn.setInstanceFollowRedirects(true);
        conn.setRequestProperty("User-Agent", "Notepad+/0.6 (Android log viewer)");
        conn.setRequestProperty("Accept", "text/plain, text/*, */*");
        String userInfo = url.getUserInfo();
        if (userInfo != null && !userInfo.isEmpty()) {
            conn.setRequestProperty("Authorization", "Basic " +
                Base64.encodeToString(java.net.URLDecoder.decode(userInfo, "UTF-8")
                    .getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP));
        } else if (authEncrypted != null && !authEncrypted.isEmpty()) {
            conn.setRequestProperty("Authorization", "Basic " +
                Base64.encodeToString(decryptSecret(authEncrypted)
                    .getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP));
        }
        if (rangeFrom > 0) {
            conn.setRequestProperty("Range", "bytes=" + rangeFrom + "-");
        }
        return conn;
    }

    private static String nameFromUrl(String urlString) {
        try {
            String path = new URL(urlString).getPath();
            if (path != null && path.length() > 1) {
                String name = path.substring(path.lastIndexOf('/') + 1);
                if (!name.isEmpty()) {
                    return java.net.URLDecoder.decode(name, "UTF-8");
                }
            }
            return new URL(urlString).getHost();
        } catch (Exception ignored) {
            return "remote.txt";
        }
    }

    /* ---------------- secret storage (Keystore AES-GCM) ---------------- */

    private static final String KEY_ALIAS = "notepad-ssh-secrets";

    static String encryptSecret(String plain) throws Exception {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, secretKey());
        byte[] iv = cipher.getIV();
        byte[] encrypted = cipher.doFinal(plain.getBytes(StandardCharsets.UTF_8));
        return Base64.encodeToString(iv, Base64.NO_WRAP) + ":" +
            Base64.encodeToString(encrypted, Base64.NO_WRAP);
    }

    static String decryptSecret(String stored) throws Exception {
        String[] parts = stored.split(":", 2);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(
            Cipher.DECRYPT_MODE,
            secretKey(),
            new GCMParameterSpec(128, Base64.decode(parts[0], Base64.NO_WRAP))
        );
        return new String(cipher.doFinal(Base64.decode(parts[1], Base64.NO_WRAP)), StandardCharsets.UTF_8);
    }

    private static SecretKey secretKey() throws Exception {
        KeyStore keyStore = KeyStore.getInstance("AndroidKeyStore");
        keyStore.load(null);
        if (keyStore.containsAlias(KEY_ALIAS)) {
            return ((KeyStore.SecretKeyEntry) keyStore.getEntry(KEY_ALIAS, null)).getSecretKey();
        }
        KeyGenerator generator = KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore"
        );
        generator.init(
            new KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build()
        );
        return generator.generateKey();
    }

    /* ---------------- shared ---------------- */

    /** Reads at most maxBytes; extra data stays for the next poll. */
    private static byte[] readUpTo(InputStream in, long maxBytes) throws Exception {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        byte[] data = new byte[16384];
        int read;
        while (buffer.size() < maxBytes &&
               (read = in.read(data, 0, (int) Math.min(data.length, maxBytes - buffer.size()))) != -1) {
            buffer.write(data, 0, read);
        }
        return buffer.toByteArray();
    }

    private static byte[] readCapped(InputStream in, long maxBytes) throws Exception {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        byte[] data = new byte[16384];
        int read;
        while ((read = in.read(data, 0, data.length)) != -1) {
            if (buffer.size() + read > maxBytes) {
                throw new Exception("内容超过大小上限，已停止读取。");
            }
            buffer.write(data, 0, read);
        }
        return buffer.toByteArray();
    }

    private static String revisionOf(byte[] bytes) throws Exception {
        byte[] hash = MessageDigest.getInstance("SHA-256").digest(bytes);
        StringBuilder hex = new StringBuilder();
        for (int i = 0; i < 8; i++) {
            hex.append(String.format("%02x", hash[i]));
        }
        return bytes.length + ":" + hex;
    }
}
