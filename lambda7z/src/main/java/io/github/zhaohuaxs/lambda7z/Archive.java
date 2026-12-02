package io.github.zhaohuaxs.lambda7z;

import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 一个已打开的归档。
 *
 * <p>{@link #getEntries()} 只解析一次头，之后的条目定位与提取都复用这份表——这是
 * 它相对"每次传路径"的静态方法的全部意义。用 {@code try-with-resources} 包住：
 *
 * <pre>{@code
 * try (Archive archive = Lambda7z.open(file, password)) {
 *     for (Entry entry : archive.getEntries()) {
 *         if (entry.isDirectory()) continue;
 *         try (InputStream in = archive.openEntry(entry)) {
 *             // 流式读，内存占用与条目大小无关
 *         }
 *     }
 * }
 * }</pre>
 *
 * <p>线程安全：除 {@link #close()} 外的方法可以并发调用，但 native 侧是一把全局锁，
 * 所以并发只会排队，不会变快。
 */
public final class Archive implements Closeable {

    private final File file;

    private final String password;

    private final List<Entry> entries;

    private final AtomicBoolean closed = new AtomicBoolean();

    Archive(File file, String password) throws Lambda7zException {
        this.file = file;
        this.password = normalizePassword(password);
        this.entries = Collections.unmodifiableList(
                Lambda7z.listInternal(file.getPath(), this.password));
    }

    /** 打开时用的文件。 */
    public File getFile() {
        return file;
    }

    /** 打开时用的密码；没给时为 null。 */
    public String getPassword() {
        return password;
    }

    /** 条目表（已缓存，不会再次解析头）。 */
    public List<Entry> getEntries() {
        ensureOpen();
        return entries;
    }

    /**
     * 归档里是否有加密条目。
     *
     * <p>头加密的归档在 {@link Lambda7z#open} 就会抛 {@link WrongPasswordException}，
     * 所以能走到这里说明只可能是"条目加密"。
     */
    public boolean isEncrypted() {
        ensureOpen();
        for (Entry entry : entries) {
            if (entry.isEncrypted()) {
                return true;
            }
        }
        return false;
    }

    /**
     * 验证另一个密码是否可用（解第一个非目录条目）。
     *
     * <p>未加密的归档给任何密码都返回 {@link PasswordVerifyResult#VALID}——密码确实
     * "够用"，这与 7-Zip 行为一致。
     */
    public PasswordVerifyResult verifyPassword(String candidate) {
        ensureOpen();
        String attempt = normalizePassword(candidate);
        List<Entry> probeEntries;
        try {
            probeEntries = Lambda7z.listInternal(file.getPath(), attempt);
        } catch (WrongPasswordException error) {
            return PasswordVerifyResult.WRONG_PASSWORD;
        } catch (Lambda7zException error) {
            return toVerifyResult(error.getReason());
        }
        Entry probe = firstFile(probeEntries);
        if (probe == null) {
            return PasswordVerifyResult.ENTRY_NOT_FOUND;
        }
        try {
            readEntry(probe, attempt);
            return PasswordVerifyResult.VALID;
        } catch (WrongPasswordException error) {
            return PasswordVerifyResult.WRONG_PASSWORD;
        } catch (Lambda7zException error) {
            return toVerifyResult(error.getReason());
        }
    }

    /**
     * 按 key 找条目：原始字节 → 名称精确 → 名称忽略大小写与空白 → 序号（校验非目录）
     * → 旧标题。
     *
     * @param name        条目名，可为 null
     * @param rawNameHex  {@link Entry#getRawNameHex()}，可为 null
     * @param index       上次记录的序号，负数或越界会被忽略
     * @param legacyTitle 旧数据里存的名字，可为 null
     * @throws EntryNotFoundException 整条链都匹配不上
     */
    public Entry findEntry(String name, String rawNameHex, int index, String legacyTitle)
            throws EntryNotFoundException {
        ensureOpen();
        // 1. 原始字节 key：跨编码检测版本最稳定
        if (!isBlank(rawNameHex)) {
            for (Entry entry : entries) {
                if (rawNameHex.equalsIgnoreCase(entry.getRawNameHex())) {
                    return entry;
                }
            }
        }
        // 2. 名称精确
        if (!isBlank(name)) {
            for (Entry entry : entries) {
                if (name.equals(entry.getPath())) {
                    return entry;
                }
            }
        }
        // 3. 名称忽略大小写与空白
        String normalizedName = normalizeName(name);
        if (!normalizedName.isEmpty()) {
            for (Entry entry : entries) {
                if (normalizeName(entry.getPath()).equals(normalizedName)) {
                    return entry;
                }
            }
        }
        // 4. 序号：校验范围与非目录，落到目录上会把整棵子树串出来
        if (index >= 0 && index < entries.size() && entries.get(index).getIndex() == index) {
            Entry candidate = entries.get(index);
            if (!candidate.isDirectory()) {
                return candidate;
            }
        }
        // 5. 旧标题
        if (!isBlank(legacyTitle) && !legacyTitle.equals(name)) {
            for (Entry entry : entries) {
                if (legacyTitle.equals(entry.getPath())) {
                    return entry;
                }
            }
            String normalizedTitle = normalizeName(legacyTitle);
            if (!normalizedTitle.isEmpty()) {
                for (Entry entry : entries) {
                    if (normalizeName(entry.getPath()).equals(normalizedTitle)) {
                        return entry;
                    }
                }
            }
        }
        throw new EntryNotFoundException(isBlank(name) ? String.valueOf(rawNameHex) : name);
    }

    /** {@link #findEntry(String, String, int, String)} 的常用形态：只按名称精确匹配。 */
    public Entry findEntry(String name) throws EntryNotFoundException {
        return findEntry(name, null, -1, null);
    }

    /**
     * 把条目解成字节数组。
     *
     * <p>适合小文件（几十 MB 以内）。大文件请用 {@link #openEntry} 或
     * {@link #extractTo}，否则会顶到堆上限。
     */
    public byte[] readEntry(Entry entry) throws Lambda7zException {
        ensureOpen();
        return readEntry(entry, password);
    }

    /**
     * 以流的方式读取条目内容。
     *
     * <p>返回的流背后有一个后台线程持续解压，队列容量 4 块（约 256 KB），所以内存
     * 占用与条目大小无关。<b>必须 close</b>，否则后台线程会阻塞在队列上。
     */
    public InputStream openEntry(Entry entry) throws Lambda7zException {
        ensureOpen();
        requireFileEntry(entry);
        final StreamPipe pipe = new StreamPipe(4);
        final InputStream reader = pipe.reader();
        final String path = file.getPath();
        final String pwd = password;
        final String raw = entry.getRawNameHex();
        Thread worker = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    Lambda7z.pump(path, pwd, raw, pipe);
                    pipe.close();
                } catch (Throwable error) {
                    pipe.fail(error);
                }
            }
        }, "lambda7z-entry-" + entry.getIndex());
        worker.setDaemon(true);
        worker.start();
        return reader;
    }

    /**
     * 把条目解到文件。先写同目录的 {@code .part} 再改名，所以目标文件要么是旧的、
     * 要么是完整的，不会是半个。
     */
    public void extractTo(Entry entry, File target) throws Lambda7zException {
        ensureOpen();
        requireFileEntry(entry);
        if (target == null) {
            throw new IllegalArgumentException("target is null");
        }
        File parent = target.getAbsoluteFile().getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs() && !parent.isDirectory()) {
            throw new Lambda7zException(Lambda7zException.Reason.IO,
                    "cannot create directory " + parent.getAbsolutePath());
        }
        File part = new File(parent, target.getName() + ".part");
        boolean done = false;
        try {
            OutputStream out = new BufferedOutputStream(new FileOutputStream(part), 64 * 1024);
            try {
                Lambda7z.pump(file.getPath(), password, entry.getRawNameHex(), out);
            } finally {
                out.close();
            }
            done = true;
        } catch (IOException error) {
            throw Lambda7z.wrap("cannot extract " + entry.getPath(), error);
        } finally {
            if (!done) {
                part.delete();
            }
        }
        if (!part.renameTo(target)) {
            // 跨卷或目标被占用：退化成复制再删，语义仍是"要么完整要么没有"。
            try {
                copyFile(part, target);
            } catch (IOException error) {
                throw Lambda7z.wrap("cannot move extracted data to " + target.getAbsolutePath(), error);
            } finally {
                part.delete();
            }
        }
    }

    @Override
    public void close() {
        closed.set(true);
    }

    // ---- 内部 ---------------------------------------------------------------

    private byte[] readEntry(Entry entry, String pwd) throws Lambda7zException {
        requireFileEntry(entry);
        int initial = (int) Math.min(Math.max(entry.getSize(), 0), 256 * 1024);
        ByteArrayOutputStream buffer = new ByteArrayOutputStream(initial);
        Lambda7z.pump(file.getPath(), pwd, entry.getRawNameHex(), buffer);
        return buffer.toByteArray();
    }

    private void ensureOpen() {
        if (closed.get()) {
            throw new IllegalStateException("archive is closed");
        }
    }

    private static void requireFileEntry(Entry entry) {
        if (entry == null) {
            throw new IllegalArgumentException("entry is null");
        }
        if (entry.isDirectory()) {
            throw new IllegalArgumentException("cannot read a directory entry: " + entry.getPath());
        }
    }

    private static Entry firstFile(List<Entry> entries) {
        for (Entry entry : entries) {
            if (!entry.isDirectory()) {
                return entry;
            }
        }
        return null;
    }

    private static PasswordVerifyResult toVerifyResult(Lambda7zException.Reason reason) {
        switch (reason) {
            case WRONG_PASSWORD:
            case NEED_PASSWORD:
                return PasswordVerifyResult.WRONG_PASSWORD;
            case UNSUPPORTED_METHOD:
                return PasswordVerifyResult.UNSUPPORTED_METHOD;
            case NOT_FOUND:
                return PasswordVerifyResult.ENTRY_NOT_FOUND;
            default:
                return PasswordVerifyResult.ERROR;
        }
    }

    private static void copyFile(File source, File target) throws IOException {
        InputStream in = new java.io.FileInputStream(source);
        try {
            OutputStream out = new BufferedOutputStream(new FileOutputStream(target), 64 * 1024);
            try {
                byte[] buffer = new byte[64 * 1024];
                int read;
                while ((read = in.read(buffer)) > 0) {
                    out.write(buffer, 0, read);
                }
            } finally {
                out.close();
            }
        } finally {
            in.close();
        }
    }

    static String normalizePassword(String password) {
        if (password == null) {
            return null;
        }
        String trimmed = password.trim();
        return trimmed.isEmpty() ? null : password;
    }

    private static boolean isBlank(String value) {
        return value == null || value.trim().isEmpty();
    }

    private static String normalizeName(String value) {
        if (value == null) {
            return "";
        }
        StringBuilder builder = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (Character.isWhitespace(c)) {
                continue;
            }
            builder.append(c == '\\' ? '/' : Character.toLowerCase(c));
        }
        return builder.toString();
    }
}
