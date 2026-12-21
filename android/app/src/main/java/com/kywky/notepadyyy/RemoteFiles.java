package com.kywky.notepadyyy;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import com.jcraft.jsch.ChannelExec;
import com.jcraft.jsch.ChannelSftp;
import com.jcraft.jsch.HostKey;
import com.jcraft.jsch.HostKeyRepository;
import com.jcraft.jsch.JSch;
import com.jcraft.jsch.Session;
import com.jcraft.jsch.SftpATTRS;
import com.jcraft.jsch.UserInfo;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.util.Properties;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.Vector;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * Remote text sources: plain HTTP(S) files and SSH servers.
 *
 * SSH supports password or private-key auth, SFTP file read/write,
 * incremental tail reads, directory listing and one-shot command
 * execution (e.g. journalctl / tail -n). Host keys are pinned on
 * first use (TOFU) and a changed key is rejected. Saved passwords
 * are encrypted with an Android Keystore key, never stored plain.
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

    /* ---------------- SSH ---------------- */

    static final class SshConfig {
        String host;
        int port = 22;
        String username;
        String password;
        String privateKey;
        String passphrase;
    }

    /* Reuse one SSH session per server: follow mode polls every 2s and
       a fresh handshake+auth each time is slow, spams server logs and
       can trip fail2ban. Sessions are evicted on any failure. */
    private static final Map<String, Session> SESSION_CACHE = new ConcurrentHashMap<>();

    private static String sessionKey(SshConfig cfg) {
        return cfg.username + "@" + cfg.host + ":" + cfg.port;
    }

    private static Session acquire(Context context, SshConfig cfg) throws Exception {
        Session cached = SESSION_CACHE.get(sessionKey(cfg));
        if (cached != null && cached.isConnected()) {
            return cached;
        }
        Session session = acquire(context, cfg);
        SESSION_CACHE.put(sessionKey(cfg), session);
        return session;
    }

    private static void evict(SshConfig cfg, Session session) {
        SESSION_CACHE.remove(sessionKey(cfg), session);
        try { session.disconnect(); } catch (Exception ignored) {}
    }

    private static Session connect(Context context, SshConfig cfg) throws Exception {
        JSch jsch = new JSch();
        jsch.setHostKeyRepository(new PinningHostKeyRepository(context));
        if (cfg.privateKey != null && !cfg.privateKey.trim().isEmpty()) {
            jsch.addIdentity(
                "notepad-key",
                cfg.privateKey.getBytes(StandardCharsets.UTF_8),
                null,
                cfg.passphrase == null ? null : cfg.passphrase.getBytes(StandardCharsets.UTF_8)
            );
        }
        Session session = jsch.getSession(cfg.username, cfg.host, cfg.port);
        if (cfg.password != null && !cfg.password.isEmpty()) {
            session.setPassword(cfg.password);
        }
        session.setUserInfo(new UserInfo() {
            public String getPassphrase() { return cfg.passphrase; }
            public String getPassword() { return cfg.password; }
            public boolean promptPassword(String message) { return cfg.password != null; }
            public boolean promptPassphrase(String message) { return cfg.passphrase != null; }
            public boolean promptYesNo(String message) { return true; }
            public void showMessage(String message) {}
        });
        Properties config = new Properties();
        config.put("StrictHostKeyChecking", "yes");
        config.put("PreferredAuthentications", "publickey,password,keyboard-interactive");
        session.setServerAliveInterval(30000);
        session.setServerAliveCountMax(3);
        session.setConfig(config);
        session.setTimeout(TIMEOUT_MS);
        session.connect(TIMEOUT_MS);
        return session;
    }

    static JSObject sshReadFile(Context context, SshConfig cfg, String path) throws Exception {
        Session session = acquire(context, cfg);
        try {
            ChannelSftp sftp = openSftp(session);
            try {
                SftpATTRS attrs = sftp.stat(path);
                long totalSize = attrs.getSize();
                boolean truncatedHead = totalSize > MAX_FILE_BYTES;
                byte[] bytes;
                if (truncatedHead) {
                    /* Huge log: open only the last 5 MiB. size stays the
                       real file size so follow mode continues from EOF,
                       and truncatedHead tells the UI not to save back. */
                    long window = 5L * 1024 * 1024;
                    try (InputStream in = sftp.get(path, null, totalSize - window)) {
                        bytes = dropPartialFirstLine(readUpTo(in, window));
                    }
                } else {
                    bytes = readCapped(sftp.get(path), MAX_FILE_BYTES);
                }
                TextFileCodec.DecodedText decoded = TextFileCodec.decode(bytes);
                JSObject ret = new JSObject();
                ret.put("name", baseName(path));
                ret.put("content", decoded.text);
                ret.put("encoding", decoded.encoding);
                ret.put("size", totalSize);
                ret.put("truncatedHead", truncatedHead);
                if (!truncatedHead) {
                    ret.put("revision", revisionOf(bytes));
                }
                return ret;
            } finally {
                sftp.disconnect();
            }
        } catch (Exception e) {
            evict(cfg, session);
            throw e;
        }
    }

    static JSObject sshTail(Context context, SshConfig cfg, String path, long offset, String encoding)
        throws Exception {
        Session session = acquire(context, cfg);
        try {
            ChannelSftp sftp = openSftp(session);
            try {
                long size = sftp.stat(path).getSize();
                JSObject ret = new JSObject();
                if (size < offset) {
                    ret.put("reset", true);
                    ret.put("content", "");
                    ret.put("offset", size);
                    ret.put("size", size);
                    return ret;
                }
                byte[] appended = new byte[0];
                if (size > offset) {
                    try (InputStream in = sftp.get(path, null, offset)) {
                        appended = readUpTo(in, MAX_TAIL_BYTES);
                    }
                }
                int holdBack = TextFileCodec.incompleteTailBytes(appended, encoding);
                int usable = appended.length - holdBack;
                byte[] usableBytes = new byte[usable];
                System.arraycopy(appended, 0, usableBytes, 0, usable);
                ret.put("reset", false);
                ret.put("content", TextFileCodec.decodeTail(usableBytes, encoding));
                ret.put("offset", offset + usable);
                ret.put("size", size);
                return ret;
            } finally {
                sftp.disconnect();
            }
        } catch (Exception e) {
            evict(cfg, session);
            throw e;
        }
    }

    static JSObject sshWriteFile(
        Context context, SshConfig cfg, String path, String content, String encoding,
        long expectedSize
    ) throws Exception {
        byte[] bytes = TextFileCodec.encode(content, encoding);
        Session session = acquire(context, cfg);
        try {
            ChannelSftp sftp = openSftp(session);
            if (expectedSize >= 0) {
                long currentSize = sftp.stat(path).getSize();
                if (currentSize != expectedSize) {
                    sftp.disconnect();
                    throw new Exception("远程文件已被其他程序修改（大小已变化），已拒绝覆盖，请重新打开比较。");
                }
            }
            try (OutputStream out = sftp.put(path, ChannelSftp.OVERWRITE)) {
                out.write(bytes);
            } finally {
                sftp.disconnect();
            }
            JSObject ret = new JSObject();
            ret.put("name", baseName(path));
            ret.put("size", bytes.length);
            ret.put("revision", revisionOf(bytes));
            return ret;
        } catch (Exception e) {
            evict(cfg, session);
            throw e;
        }
    }

    static JSObject sshListDir(Context context, SshConfig cfg, String path) throws Exception {
        Session session = acquire(context, cfg);
        try {
            ChannelSftp sftp = openSftp(session);
            try {
                String dir = path == null || path.trim().isEmpty() ? "." : path.trim();
                Vector<ChannelSftp.LsEntry> entries = sftp.ls(dir);
                JSArray files = new JSArray();
                int count = 0;
                for (ChannelSftp.LsEntry entry : entries) {
                    String name = entry.getFilename();
                    if (".".equals(name) || "..".equals(name)) {
                        continue;
                    }
                    JSObject file = new JSObject();
                    file.put("name", name);
                    file.put("path", joinPath(dir, name));
                    file.put("isDir", entry.getAttrs().isDir());
                    file.put("size", entry.getAttrs().getSize());
                    files.put(file);
                    if (++count >= 500) {
                        break;
                    }
                }
                JSObject ret = new JSObject();
                ret.put("name", dir);
                ret.put("files", files);
                ret.put("truncated", count >= 500);
                return ret;
            } finally {
                sftp.disconnect();
            }
        } catch (Exception e) {
            evict(cfg, session);
            throw e;
        }
    }

    static JSObject sshExec(Context context, SshConfig cfg, String command) throws Exception {
        Session session = acquire(context, cfg);
        try {
            ChannelExec channel = (ChannelExec) session.openChannel("exec");
            channel.setCommand(command);
            channel.setInputStream(null);
            ByteArrayOutputStream errBuffer = new ByteArrayOutputStream();
            channel.setErrStream(errBuffer);
            InputStream in = channel.getInputStream();
            channel.connect(TIMEOUT_MS);
            /* Poll with a deadline so a never-ending command (tail -f
               typed by mistake) returns what it printed instead of
               hanging the tab forever. */
            ByteArrayOutputStream outBuffer = new ByteArrayOutputStream();
            byte[] chunk = new byte[16384];
            long deadline = System.currentTimeMillis() + 30000;
            boolean timedOut = false;
            while (true) {
                int available = in.available();
                if (available > 0) {
                    int read = in.read(chunk, 0, Math.min(chunk.length, available));
                    if (read == -1) {
                        break;
                    }
                    if (outBuffer.size() + read > MAX_TAIL_BYTES) {
                        outBuffer.write(chunk, 0, (int) (MAX_TAIL_BYTES - outBuffer.size()));
                        break;
                    }
                    outBuffer.write(chunk, 0, read);
                } else if (channel.isClosed()) {
                    break;
                } else if (System.currentTimeMillis() > deadline) {
                    timedOut = true;
                    break;
                } else {
                    Thread.sleep(60);
                }
            }
            int exitStatus = channel.getExitStatus();
            channel.disconnect();
            byte[] bytes = outBuffer.toByteArray();
            TextFileCodec.DecodedText decoded = TextFileCodec.decode(bytes);
            String text = decoded.text;
            if (timedOut) {
                text += "\n[命令 30 秒未结束，已停止并显示已输出部分]";
            } else if (bytes.length >= MAX_TAIL_BYTES) {
                text += "\n[输出超过 8 MiB，已截断]";
            }
            String err = errBuffer.toString(StandardCharsets.UTF_8.name());
            if (!err.trim().isEmpty()) {
                text = text + (text.endsWith("\n") || text.isEmpty() ? "" : "\n") + err;
            }
            JSObject ret = new JSObject();
            ret.put("content", text);
            ret.put("encoding", decoded.encoding);
            ret.put("size", bytes.length);
            ret.put("exitStatus", exitStatus);
            return ret;
        } catch (Exception e) {
            evict(cfg, session);
            throw e;
        }
    }

    private static ChannelSftp openSftp(Session session) throws Exception {
        ChannelSftp sftp = (ChannelSftp) session.openChannel("sftp");
        sftp.connect(TIMEOUT_MS);
        return sftp;
    }

    private static String baseName(String path) {
        String p = path.endsWith("/") ? path.substring(0, path.length() - 1) : path;
        int idx = p.lastIndexOf('/');
        return idx >= 0 && idx < p.length() - 1 ? p.substring(idx + 1) : p;
    }

    private static String joinPath(String dir, String name) {
        if (".".equals(dir)) {
            return name;
        }
        return dir.endsWith("/") ? dir + name : dir + "/" + name;
    }

    /* Host key pinning: trust on first use, reject on change. */
    private static final class PinningHostKeyRepository implements HostKeyRepository {
        private final SharedPreferences prefs;

        PinningHostKeyRepository(Context context) {
            prefs = context.getSharedPreferences("ssh-host-keys", Context.MODE_PRIVATE);
        }

        public int check(String host, byte[] key) {
            String fingerprint = fingerprint(key);
            String stored = prefs.getString(host, null);
            if (stored == null) {
                prefs.edit().putString(host, fingerprint).apply();
                return OK;
            }
            return stored.equals(fingerprint) ? OK : CHANGED;
        }

        public void add(HostKey hostkey, UserInfo ui) {}

        public void remove(String host, String type) {
            prefs.edit().remove(host).apply();
        }

        public void remove(String host, String type, byte[] key) {
            remove(host, type);
        }

        public String getKnownHostsRepositoryID() {
            return "notepad-pinned-host-keys";
        }

        public HostKey[] getHostKey() {
            return new HostKey[0];
        }

        public HostKey[] getHostKey(String host, String type) {
            return new HostKey[0];
        }

        private String fingerprint(byte[] key) {
            try {
                byte[] hash = MessageDigest.getInstance("SHA-256").digest(key);
                return Base64.encodeToString(hash, Base64.NO_WRAP);
            } catch (Exception e) {
                return "";
            }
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
