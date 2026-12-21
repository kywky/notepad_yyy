package com.kywky.notepadyyy;

import android.app.Activity;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import android.view.View;
import androidx.activity.result.ActivityResult;
import androidx.documentfile.provider.DocumentFile;
import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.ActivityCallback;
import com.getcapacitor.annotation.CapacitorPlugin;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.CharacterCodingException;
import java.security.MessageDigest;

/**
 * File access for the log/text editor.
 *
 * Reads are encoding-aware (UTF-8 / UTF-16 / GBK), size-capped and
 * return a content revision so writes can detect external changes
 * instead of silently overwriting them. readTextFileTail supports
 * tail -f style following by returning only appended bytes.
 */
@CapacitorPlugin(name = "NotepadFiles")
public class NotepadFilesPlugin extends Plugin {

    private static final int MAX_DIRECTORY_FILES = 500;
    private static final long MAX_FILE_BYTES = 50L * 1024 * 1024;
    private static final long MAX_TAIL_BYTES = 8L * 1024 * 1024;

    static final class FileTooLargeException extends Exception {
        FileTooLargeException() {
            super("文件超过 50 MiB 安全上限，请先拆分日志。");
        }
    }

    @PluginMethod
    public void exitApp(PluginCall call) {
        getActivity().runOnUiThread(() -> {
            getActivity().finish();
            call.resolve();
        });
    }

    @PluginMethod
    public void setFullscreen(PluginCall call) {
        boolean enabled = Boolean.TRUE.equals(call.getBoolean("enabled", false));
        getActivity().runOnUiThread(() -> {
            View decorView = getActivity().getWindow().getDecorView();
            if (enabled) {
                decorView.setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY |
                    View.SYSTEM_UI_FLAG_FULLSCREEN |
                    View.SYSTEM_UI_FLAG_HIDE_NAVIGATION |
                    View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN |
                    View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION |
                    View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                );
            } else {
                decorView.setSystemUiVisibility(View.SYSTEM_UI_FLAG_VISIBLE);
            }
            call.resolve();
        });
    }

    @PluginMethod
    public void openTextFile(PluginCall call) {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        intent.addFlags(
            Intent.FLAG_GRANT_READ_URI_PERMISSION |
            Intent.FLAG_GRANT_WRITE_URI_PERMISSION |
            Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
        );
        try {
            startActivityForResult(call, intent, "handleOpenTextFile");
        } catch (Exception error) {
            call.reject("Could not open file picker.", error);
        }
    }

    @ActivityCallback
    private void handleOpenTextFile(PluginCall call, ActivityResult result) {
        if (call == null) {
            return;
        }
        if (result.getResultCode() != Activity.RESULT_OK || result.getData() == null || result.getData().getData() == null) {
            JSObject ret = new JSObject();
            ret.put("cancelled", true);
            call.resolve(ret);
            return;
        }
        Uri uri = result.getData().getData();
        persistUriPermission(result.getData(), uri);
        readUriAsync(call, uri);
    }

    @PluginMethod
    public void openDirectory(PluginCall call) {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        intent.addFlags(
            Intent.FLAG_GRANT_READ_URI_PERMISSION |
            Intent.FLAG_GRANT_WRITE_URI_PERMISSION |
            Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION |
            Intent.FLAG_GRANT_PREFIX_URI_PERMISSION
        );
        try {
            startActivityForResult(call, intent, "handleOpenDirectory");
        } catch (Exception error) {
            call.reject("Could not open directory picker.", error);
        }
    }

    @ActivityCallback
    private void handleOpenDirectory(PluginCall call, ActivityResult result) {
        if (call == null) {
            return;
        }
        if (result.getResultCode() != Activity.RESULT_OK || result.getData() == null || result.getData().getData() == null) {
            JSObject ret = new JSObject();
            ret.put("cancelled", true);
            call.resolve(ret);
            return;
        }
        Uri uri = result.getData().getData();
        persistUriPermission(result.getData(), uri);
        DocumentFile root = DocumentFile.fromTreeUri(getContext(), uri);
        if (root == null || !root.isDirectory()) {
            call.reject("Could not read selected directory.");
            return;
        }
        new Thread(() -> {
            try {
                JSArray files = new JSArray();
                int[] count = new int[] { 0 };
                collectDirectoryFiles(root, "", files, count);
                JSObject ret = new JSObject();
                ret.put("name", root.getName() == null ? "目录" : root.getName());
                ret.put("files", files);
                ret.put("truncated", count[0] >= MAX_DIRECTORY_FILES);
                resolveOnUi(call, ret);
            } catch (Exception error) {
                rejectOnUi(call, "Could not list selected directory.", null, error);
            }
        }, "notepad-directory-reader").start();
    }

    @PluginMethod
    public void readTextFile(PluginCall call) {
        String uriString = call.getString("uri");
        if (uriString == null || uriString.trim().isEmpty()) {
            call.reject("File URI is required.");
            return;
        }
        readUriAsync(call, Uri.parse(uriString));
    }

    /**
     * Incremental tail read for follow mode. Returns only the bytes
     * appended after {@code offset}; {@code reset=true} means the file
     * shrank or rotated and the caller should reload it in full.
     */
    @PluginMethod
    public void readTextFileTail(PluginCall call) {
        String uriString = call.getString("uri");
        if (uriString == null || uriString.trim().isEmpty()) {
            call.reject("File URI is required.");
            return;
        }
        // PluginCall.getLong only accepts Long values, but JSON numbers
        // arriving from JS are Integer when they fit in 32 bits.
        long offset = call.getData().optLong("offset", 0L);
        String encoding = call.getString("encoding", "utf-8");
        Uri uri = Uri.parse(uriString);

        new Thread(() -> {
            try {
                long size = querySize(uri);
                JSObject ret = new JSObject();
                if (size >= 0 && size < offset) {
                    ret.put("reset", true);
                    ret.put("size", size);
                    ret.put("content", "");
                    ret.put("offset", size);
                    resolveOnUi(call, ret);
                    return;
                }
                byte[] appended = readRange(uri, offset, MAX_TAIL_BYTES);
                int holdBack = TextFileCodec.incompleteTailBytes(appended, encoding);
                int usable = appended.length - holdBack;
                byte[] usableBytes = new byte[usable];
                System.arraycopy(appended, 0, usableBytes, 0, usable);
                ret.put("reset", false);
                ret.put("content", TextFileCodec.decodeTail(usableBytes, encoding));
                ret.put("offset", offset + usable);
                ret.put("size", size >= 0 ? size : offset + appended.length);
                resolveOnUi(call, ret);
            } catch (Exception error) {
                rejectOnUi(call, "Could not read file tail.", null, error);
            }
        }, "notepad-tail-reader").start();
    }

    @PluginMethod
    public void saveTextFile(PluginCall call) {
        String fileName = call.getString("fileName", "Untitled.txt");
        String mimeType = call.getString("mimeType", "text/plain;charset=utf-8");

        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType(mimeType);
        intent.putExtra(Intent.EXTRA_TITLE, fileName);
        intent.addFlags(
            Intent.FLAG_GRANT_READ_URI_PERMISSION |
            Intent.FLAG_GRANT_WRITE_URI_PERMISSION |
            Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
        );
        try {
            startActivityForResult(call, intent, "handleSaveTextFile");
        } catch (Exception error) {
            call.reject("Could not open save dialog.", error);
        }
    }

    @ActivityCallback
    private void handleSaveTextFile(PluginCall call, ActivityResult result) {
        if (call == null) {
            return;
        }
        if (result.getResultCode() != Activity.RESULT_OK || result.getData() == null || result.getData().getData() == null) {
            JSObject ret = new JSObject();
            ret.put("cancelled", true);
            call.resolve(ret);
            return;
        }
        Uri uri = result.getData().getData();
        persistUriPermission(result.getData(), uri);
        String content = call.getString("content", "");
        String encoding = call.getString("encoding", "utf-8");
        writeUriAsync(call, uri, content, encoding, null);
    }

    @PluginMethod
    public void writeTextFile(PluginCall call) {
        String uriString = call.getString("uri");
        if (uriString == null || uriString.trim().isEmpty()) {
            call.reject("File URI is required.");
            return;
        }
        String content = call.getString("content", "");
        String encoding = call.getString("encoding", "utf-8");
        String expectedRevision = call.getString("expectedRevision");
        writeUriAsync(call, Uri.parse(uriString), content, encoding, expectedRevision);
    }


    /* ---------- remote sources: HTTP + SSH ---------- */

    @PluginMethod
    public void fetchHttpText(PluginCall call) {
        String url = call.getString("url");
        if (url == null || url.trim().isEmpty()) {
            call.reject("URL is required.");
            return;
        }
        new Thread(() -> {
            try {
                resolveOnUi(call, RemoteFiles.httpRead(url.trim(), call.getString("authEncrypted")));
            } catch (Exception error) {
                rejectOnUi(call, error.getMessage() == null ? "无法打开该地址。" : error.getMessage(), null, error);
            }
        }, "notepad-http-reader").start();
    }

    @PluginMethod
    public void fetchHttpTail(PluginCall call) {
        String url = call.getString("url");
        long offset = call.getData().optLong("offset", 0L);
        String encoding = call.getString("encoding", "utf-8");
        new Thread(() -> {
            try {
                resolveOnUi(call, RemoteFiles.httpTail(url, offset, encoding, call.getString("authEncrypted")));
            } catch (Exception error) {
                rejectOnUi(call, "跟随读取失败。", null, error);
            }
        }, "notepad-http-tail").start();
    }

    private RemoteFiles.SshConfig sshConfig(PluginCall call) throws Exception {
        RemoteFiles.SshConfig cfg = new RemoteFiles.SshConfig();
        cfg.host = call.getString("host");
        cfg.port = call.getData().optInt("port", 22);
        cfg.username = call.getString("username");
        cfg.password = call.getString("password");
        String encrypted = call.getString("passwordEncrypted");
        if ((cfg.password == null || cfg.password.isEmpty()) && encrypted != null && !encrypted.isEmpty()) {
            cfg.password = RemoteFiles.decryptSecret(encrypted);
        }
        cfg.privateKey = call.getString("privateKey");
        String keyEncrypted = call.getString("privateKeyEncrypted");
        if ((cfg.privateKey == null || cfg.privateKey.isEmpty()) && keyEncrypted != null && !keyEncrypted.isEmpty()) {
            cfg.privateKey = RemoteFiles.decryptSecret(keyEncrypted);
        }
        cfg.passphrase = call.getString("passphrase");
        String passEncrypted = call.getString("passphraseEncrypted");
        if ((cfg.passphrase == null || cfg.passphrase.isEmpty()) &&
            passEncrypted != null && !passEncrypted.isEmpty()) {
            cfg.passphrase = RemoteFiles.decryptSecret(passEncrypted);
        }
        if (cfg.host == null || cfg.host.trim().isEmpty() ||
            cfg.username == null || cfg.username.trim().isEmpty()) {
            throw new Exception("请填写 SSH 主机和用户名。");
        }
        cfg.host = cfg.host.trim();
        cfg.username = cfg.username.trim();
        return cfg;
    }

    private interface SshAction {
        JSObject run(RemoteFiles.SshConfig cfg) throws Exception;
    }

    private void sshAsync(PluginCall call, String threadName, SshAction action) {
        new Thread(() -> {
            try {
                resolveOnUi(call, action.run(sshConfig(call)));
            } catch (Exception error) {
                String message = error.getMessage() == null ? "SSH 连接失败。" : error.getMessage();
                if (message.contains("HostKey has been changed") || message.contains("reject HostKey")) {
                    message = "服务器主机密钥已变更，已拒绝连接。如确认是服务器重装，请在更多菜单清除已保存的主机密钥。";
                } else if (message.contains("Auth fail")) {
                    message = "SSH 认证失败，请检查用户名、密码或私钥。";
                } else if (message.contains("timeout") || message.contains("UnknownHost")) {
                    message = "无法连接 SSH 服务器，请检查主机、端口和网络。";
                }
                rejectOnUi(call, message, null, error);
            }
        }, threadName).start();
    }

    @PluginMethod
    public void sshReadFile(PluginCall call) {
        String path = call.getString("path");
        sshAsync(call, "notepad-ssh-read", cfg -> RemoteFiles.sshReadFile(getContext(), cfg, path));
    }

    @PluginMethod
    public void sshTail(PluginCall call) {
        String path = call.getString("path");
        long offset = call.getData().optLong("offset", 0L);
        String encoding = call.getString("encoding", "utf-8");
        sshAsync(call, "notepad-ssh-tail", cfg -> RemoteFiles.sshTail(getContext(), cfg, path, offset, encoding));
    }

    @PluginMethod
    public void sshWriteFile(PluginCall call) {
        String path = call.getString("path");
        String content = call.getString("content", "");
        String encoding = call.getString("encoding", "utf-8");
        long expectedSize = call.getData().optLong("expectedSize", -1L);
        sshAsync(call, "notepad-ssh-write", cfg -> RemoteFiles.sshWriteFile(getContext(), cfg, path, content, encoding, expectedSize));
    }

    @PluginMethod
    public void sshListDir(PluginCall call) {
        String path = call.getString("path", ".");
        sshAsync(call, "notepad-ssh-list", cfg -> RemoteFiles.sshListDir(getContext(), cfg, path));
    }

    @PluginMethod
    public void sshExec(PluginCall call) {
        String command = call.getString("command");
        if (command == null || command.trim().isEmpty()) {
            call.reject("请输入要执行的命令。");
            return;
        }
        sshAsync(call, "notepad-ssh-exec", cfg -> RemoteFiles.sshExec(getContext(), cfg, command.trim()));
    }

    @PluginMethod
    public void encryptSecret(PluginCall call) {
        String plain = call.getString("plain", "");
        try {
            JSObject ret = new JSObject();
            ret.put("encrypted", plain.isEmpty() ? "" : RemoteFiles.encryptSecret(plain));
            call.resolve(ret);
        } catch (Exception error) {
            call.reject("无法加密保存凭据。", error);
        }
    }

    @PluginMethod
    public void clearSshHostKeys(PluginCall call) {
        getContext().getSharedPreferences("ssh-host-keys", android.content.Context.MODE_PRIVATE)
            .edit().clear().apply();
        call.resolve();
    }

    private void writeUriAsync(
        PluginCall call, Uri uri, String content, String encoding, String expectedRevision
    ) {
        new Thread(() -> {
            try {
                if (expectedRevision != null && !expectedRevision.isEmpty()) {
                    String currentRevision = revisionOf(readAllBytes(uri));
                    if (!expectedRevision.equals(currentRevision)) {
                        rejectOnUi(
                            call,
                            "文件已在其他位置修改。请重新打开并比较内容，或另存为新文件。",
                            "FILE_CONFLICT",
                            null
                        );
                        return;
                    }
                }
                byte[] bytes;
                try {
                    bytes = TextFileCodec.encode(content, encoding);
                } catch (CharacterCodingException unrepresentable) {
                    rejectOnUi(
                        call,
                        "此编码无法保存全部字符，请选择 UTF-8 另存为。原文件未改动。",
                        "ENCODING_UNREPRESENTABLE",
                        null
                    );
                    return;
                }
                try (OutputStream outputStream = getContext().getContentResolver().openOutputStream(uri, "wt")) {
                    if (outputStream == null) {
                        rejectOnUi(call, "保存失败，请保留当前草稿并另存到其他位置。", "WRITE_ERROR", null);
                        return;
                    }
                    outputStream.write(bytes);
                }
                JSObject ret = new JSObject();
                ret.put("uri", uri.toString());
                ret.put("name", getDisplayName(uri));
                ret.put("encoding", encoding);
                ret.put("size", bytes.length);
                ret.put("revision", revisionOf(bytes));
                resolveOnUi(call, ret);
            } catch (Exception error) {
                rejectOnUi(call, "保存失败，请保留当前草稿并另存到其他位置。", "WRITE_ERROR", error);
            }
        }, "notepad-file-writer").start();
    }

    private void readUriAsync(PluginCall call, Uri uri) {
        new Thread(() -> {
            try {
                resolveOnUi(call, readUri(uri));
            } catch (Exception error) {
                rejectOnUi(call, readErrorMessage(error), null, error);
            }
        }, "notepad-file-reader").start();
    }

    private JSObject readUri(Uri uri) throws Exception {
        long totalSize = querySize(uri);
        boolean truncatedHead = totalSize > MAX_FILE_BYTES;
        byte[] bytes;
        if (truncatedHead) {
            long window = 5L * 1024 * 1024;
            bytes = RemoteFiles.dropPartialFirstLine(readRange(uri, totalSize - window, window));
        } else {
            bytes = readAllBytes(uri);
            totalSize = bytes.length;
        }
        TextFileCodec.DecodedText decoded = TextFileCodec.decode(bytes);
        JSObject ret = new JSObject();
        ret.put("name", getDisplayName(uri));
        ret.put("content", decoded.text);
        ret.put("encoding", decoded.encoding);
        ret.put("uri", uri.toString());
        ret.put("size", totalSize);
        ret.put("truncatedHead", truncatedHead);
        if (!truncatedHead) {
            ret.put("revision", revisionOf(bytes));
        }
        return ret;
    }

    private byte[] readAllBytes(Uri uri) throws Exception {
        try (InputStream inputStream = getContext().getContentResolver().openInputStream(uri)) {
            if (inputStream == null) {
                throw new IllegalStateException("Input stream is not available.");
            }
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            byte[] data = new byte[16384];
            int read;
            long total = 0;
            while ((read = inputStream.read(data, 0, data.length)) != -1) {
                total += read;
                if (total > MAX_FILE_BYTES) {
                    throw new FileTooLargeException();
                }
                buffer.write(data, 0, read);
            }
            return buffer.toByteArray();
        }
    }

    private byte[] readRange(Uri uri, long offset, long maxBytes) throws Exception {
        try (InputStream inputStream = getContext().getContentResolver().openInputStream(uri)) {
            if (inputStream == null) {
                throw new IllegalStateException("Input stream is not available.");
            }
            long remaining = offset;
            while (remaining > 0) {
                long skipped = inputStream.skip(remaining);
                if (skipped <= 0) {
                    if (inputStream.read() == -1) {
                        break;
                    }
                    skipped = 1;
                }
                remaining -= skipped;
            }
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            byte[] data = new byte[16384];
            int read;
            while (buffer.size() < maxBytes &&
                   (read = inputStream.read(data, 0, (int) Math.min(data.length, maxBytes - buffer.size()))) != -1) {
                buffer.write(data, 0, read);
            }
            return buffer.toByteArray();
        }
    }

    private long querySize(Uri uri) {
        try (ParcelFileDescriptor descriptor =
                 getContext().getContentResolver().openFileDescriptor(uri, "r")) {
            if (descriptor != null && descriptor.getStatSize() >= 0) {
                return descriptor.getStatSize();
            }
        } catch (Exception ignored) {
            // Fall through to the column query below.
        }
        try (
            Cursor cursor = getContext()
                .getContentResolver()
                .query(uri, new String[] { OpenableColumns.SIZE }, null, null, null)
        ) {
            if (cursor != null && cursor.moveToFirst()) {
                int index = cursor.getColumnIndex(OpenableColumns.SIZE);
                if (index >= 0 && !cursor.isNull(index)) {
                    return cursor.getLong(index);
                }
            }
        } catch (Exception ignored) {
            // Unknown size; the caller treats -1 as "just read the range".
        }
        return -1;
    }

    private String revisionOf(byte[] bytes) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        byte[] hash = digest.digest(bytes);
        StringBuilder hex = new StringBuilder();
        for (int i = 0; i < 8; i++) {
            hex.append(String.format("%02x", hash[i]));
        }
        return bytes.length + ":" + hex;
    }

    private String readErrorMessage(Exception error) {
        if (error instanceof FileTooLargeException) {
            return error.getMessage();
        }
        if (error instanceof TextFileCodec.BinaryFileException) {
            return "所选内容似乎是二进制文件，未将其作为文本打开或修改。";
        }
        return "无法读取文件，请确认它仍存在且已授予访问权限。";
    }

    private void collectDirectoryFiles(DocumentFile directory, String parentPath, JSArray files, int[] count) {
        if (count[0] >= MAX_DIRECTORY_FILES) {
            return;
        }
        for (DocumentFile child : directory.listFiles()) {
            if (count[0] >= MAX_DIRECTORY_FILES) {
                return;
            }
            String name = child.getName() == null ? "未命名" : child.getName();
            String path = parentPath.isEmpty() ? name : parentPath + "/" + name;
            if (child.isDirectory()) {
                collectDirectoryFiles(child, path, files, count);
            } else if (child.isFile()) {
                JSObject file = new JSObject();
                file.put("name", name);
                file.put("path", path);
                file.put("uri", child.getUri().toString());
                files.put(file);
                count[0] += 1;
            }
        }
    }

    @Override
    protected void handleOnNewIntent(Intent intent) {
        new Thread(() -> {
            JSObject file = readIntentFile(intent);
            if (file != null) {
                notifyListeners("openFile", file, true);
            }
        }, "notepad-intent-reader").start();
    }

    private JSObject readIntentFile(Intent intent) {
        if (intent == null) {
            return null;
        }
        String action = intent.getAction();
        Uri uri = null;
        if (Intent.ACTION_VIEW.equals(action)) {
            uri = intent.getData();
        } else if (Intent.ACTION_SEND.equals(action)) {
            uri = intent.getParcelableExtra(Intent.EXTRA_STREAM);
            if (uri == null) {
                CharSequence sharedText = intent.getCharSequenceExtra(Intent.EXTRA_TEXT);
                if (sharedText != null) {
                    JSObject ret = new JSObject();
                    ret.put("name", "Shared.txt");
                    ret.put("content", sharedText.toString());
                    ret.put("encoding", "utf-8");
                    ret.put("revision", "");
                    return ret;
                }
                return null;
            }
        }
        if (uri == null) {
            return null;
        }
        try {
            return readUri(uri);
        } catch (Exception error) {
            JSObject ret = new JSObject();
            ret.put("error", readErrorMessage(error));
            return ret;
        }
    }

    private void persistUriPermission(Intent data, Uri uri) {
        int flags = data.getFlags() &
            (Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        if (flags == 0) {
            return;
        }
        try {
            getContext().getContentResolver().takePersistableUriPermission(uri, flags);
        } catch (SecurityException ignored) {}
    }

    private String getDisplayName(Uri uri) {
        try (
            Cursor cursor = getContext()
                .getContentResolver()
                .query(uri, new String[] { OpenableColumns.DISPLAY_NAME }, null, null, null)
        ) {
            if (cursor != null && cursor.moveToFirst()) {
                int index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (index >= 0) {
                    String name = cursor.getString(index);
                    if (name != null && !name.trim().isEmpty()) {
                        return name;
                    }
                }
            }
        } catch (Exception ignored) {
            // Fall through to the URI fallback below.
        }
        String fallback = uri.getLastPathSegment();
        return fallback == null || fallback.trim().isEmpty() ? "Untitled.txt" : fallback;
    }

    private void resolveOnUi(PluginCall call, JSObject result) {
        getActivity().runOnUiThread(() -> call.resolve(result));
    }

    private void rejectOnUi(PluginCall call, String message, String code, Exception error) {
        getActivity().runOnUiThread(() -> {
            if (code != null) {
                call.reject(message, code, error);
            } else if (error != null) {
                call.reject(message, error);
            } else {
                call.reject(message);
            }
        });
    }
}
