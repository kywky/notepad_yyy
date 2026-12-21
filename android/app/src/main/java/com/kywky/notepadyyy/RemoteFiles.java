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

    static JSObject httpRead(String urlString) throws Exception {
        HttpURLConnection conn = openHttp(urlString, -1);
        try {
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) {
                throw new Exception("HTTP " + code + "，无法打开该地址。");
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

    static JSObject httpTail(String urlString, long offset, String encoding) throws Exception {
        HttpURLConnection conn = openHttp(urlString, offset);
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
            byte[] appended = readCapped(conn.getInputStream(), MAX_TAIL_BYTES);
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

    private static HttpURLConnection openHttp(String urlString, long rangeFrom) throws Exception {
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
        session.setConfig(config);
        session.setTimeout(TIMEOUT_MS);
        session.connect(TIMEOUT_MS);
        return session;
    }

    static JSObject sshReadFile(Context context, SshConfig cfg, String path) throws Exception {
        Session session = connect(context, cfg);
        try {
            ChannelSftp sftp = openSftp(session);
            try {
                SftpATTRS attrs = sftp.stat(path);
                if (attrs.getSize() > MAX_FILE_BYTES) {
                    throw new Exception("远程文件超过 50 MiB 安全上限，请用命令模式 tail 一部分。");
                }
                byte[] bytes = readCapped(sftp.get(path), MAX_FILE_BYTES);
                TextFileCodec.DecodedText decoded = TextFileCodec.decode(bytes);
                JSObject ret = new JSObject();
                ret.put("name", baseName(path));
                ret.put("content", decoded.text);
                ret.put("encoding", decoded.encoding);
                ret.put("size", bytes.length);
                ret.put("revision", revisionOf(bytes));
                return ret;
            } finally {
                sftp.disconnect();
            }
        } finally {
            session.disconnect();
        }
    }

    static JSObject sshTail(Context context, SshConfig cfg, String path, long offset, String encoding)
        throws Exception {
        Session session = connect(context, cfg);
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
                        appended = readCapped(in, MAX_TAIL_BYTES);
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
        } finally {
            session.disconnect();
        }
    }

    static JSObject sshWriteFile(
        Context context, SshConfig cfg, String path, String content, String encoding
    ) throws Exception {
        byte[] bytes = TextFileCodec.encode(content, encoding);
        Session session = connect(context, cfg);
        try {
            ChannelSftp sftp = openSftp(session);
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
        } finally {
            session.disconnect();
        }
    }

    static JSObject sshListDir(Context context, SshConfig cfg, String path) throws Exception {
        Session session = connect(context, cfg);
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
        } finally {
            session.disconnect();
        }
    }

    static JSObject sshExec(Context context, SshConfig cfg, String command) throws Exception {
        Session session = connect(context, cfg);
        try {
            ChannelExec channel = (ChannelExec) session.openChannel("exec");
            channel.setCommand(command);
            channel.setInputStream(null);
            ByteArrayOutputStream errBuffer = new ByteArrayOutputStream();
            channel.setErrStream(errBuffer);
            InputStream in = channel.getInputStream();
            channel.connect(TIMEOUT_MS);
            byte[] bytes = readCapped(in, MAX_TAIL_BYTES);
            long deadline = System.currentTimeMillis() + 30000;
            while (!channel.isClosed() && System.currentTimeMillis() < deadline) {
                Thread.sleep(100);
            }
            int exitStatus = channel.getExitStatus();
            channel.disconnect();
            String text = new String(bytes, StandardCharsets.UTF_8);
            String err = errBuffer.toString(StandardCharsets.UTF_8.name());
            if (!err.trim().isEmpty()) {
                text = text + (text.endsWith("\n") || text.isEmpty() ? "" : "\n") + err;
            }
            JSObject ret = new JSObject();
            ret.put("content", text);
            ret.put("encoding", "utf-8");
            ret.put("size", bytes.length);
            ret.put("exitStatus", exitStatus);
            return ret;
        } finally {
            session.disconnect();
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
