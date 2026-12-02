package io.github.zhaohuaxs.lambda7z;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * 7-Zip 引擎的入口。
 *
 * <pre>{@code
 * Lambda7z.init(context.getCacheDir());          // 进程内一次
 * try (Archive archive = Lambda7z.open(file, password)) {
 *     for (Entry entry : archive.getEntries()) { ... }
 * }
 * }</pre>
 *
 * <p>契约：
 *
 * <ul>
 *   <li><b>所有方法都是同步阻塞的</b>，调用方自行放到后台线程。native 侧用一把全局锁
 *       串行化引擎调用（7-Zip 控制台前端有全局状态），并发调用不会崩，但会排队。
 *   <li>必须在第一次使用前调一次 {@link #init(File)}：引擎要把日志写进应用私有目录，
 *       而它不知道 Context。没调会抛 {@link IllegalStateException}。
 *   <li>{@link #init(File)} 之前不要触发类初始化里的 native 调用——{@link #ensureLoaded()}
 *       是显式的，JVM 单测一碰这个类就抛 {@link UnsatisfiedLinkError}。
 * </ul>
 */
public final class Lambda7z {

    /**
     * 公开 API 的契约版本。做不兼容改动时 +1，消费方可以在运行时判断能不能用某个
     * 方法（AAR 版本号不等于 API 版本）。
     */
    public static final int API_VERSION = 2;

    private Lambda7z() {
    }

    private static volatile boolean loaded;

    private static volatile boolean initialised;

    /**
     * 指定引擎的工作目录（放日志与临时文件）。幂等，但<strong>必须在第一次
     * {@link #open} 之前</strong>调用。
     *
     * @param workDir 应用私有目录，例如 {@code getCacheDir()}；不要传外置存储，
     *                引擎会在里面建日志文件
     */
    public static void init(File workDir) {
        ensureLoaded();
        if (workDir == null) {
            throw new IllegalArgumentException("workDir is null");
        }
        synchronized (Lambda7z.class) {
            if (initialised) {
                return;
            }
            nativeInit(workDir.getAbsolutePath());
            initialised = true;
        }
    }

    /** 引擎标识，用于诊断与 UI 状态行。 */
    public static String engineName() {
        ensureLoaded();
        return nativeEngineName();
    }

    /** 打开归档（无密码）。失败抛 {@link Lambda7zException}。 */
    public static Archive open(File archive) throws Lambda7zException {
        return open(archive, null);
    }

    /**
     * 打开归档。这一步会解析一次头并缓存条目表，所以"打不开"在这里就暴露出来，
     * 而不是等到第一次取条目。
     *
     * @param password 可为 null；头加密归档不给密码会抛 {@link WrongPasswordException}
     */
    public static Archive open(File archive, String password) throws Lambda7zException {
        requireInitialised();
        if (archive == null) {
            throw new IllegalArgumentException("archive is null");
        }
        return new Archive(archive, password);
    }

    /**
     * 这个文件是不是我们能读的归档（会实际解析一次头）。
     *
     * <p>加密归档返回 true——"要密码"和"格式不认识"是两件事。
     */
    public static boolean canOpen(File archive) {
        if (archive == null) {
            return false;
        }
        try (Archive ignored = open(archive)) {
            return true;
        } catch (WrongPasswordException encrypted) {
            return true;
        } catch (IOException unsupported) {
            return false;
        }
    }

    /** {@link Archive#getEntries()} 的便利版：只想知道有哪些条目时用。 */
    public static List<Entry> list(File archive, String password) throws Lambda7zException {
        try (Archive opened = open(archive, password)) {
            return opened.getEntries();
        }
    }

    /**
     * 归档是否需要密码。
     *
     * @return 头加密或有加密条目时为 true
     * @throws Lambda7zException 归档打不开——<b>不要吞成 false</b>，那不是密码问题
     */
    public static boolean isEncrypted(File archive) throws Lambda7zException {
        try (Archive opened = open(archive)) {
            return opened.isEncrypted();
        } catch (WrongPasswordException headEncrypted) {
            return true;
        }
    }

    /**
     * 验证密码。等价于 {@code open(archive, password).verifyPassword(password)}，
     * 但不需要调用方自己管 {@link Archive} 的生命周期。
     */
    public static PasswordVerifyResult verifyPassword(File archive, String password) {
        Archive opened = null;
        try {
            opened = open(archive, password);
            return opened.verifyPassword(password);
        } catch (WrongPasswordException wrong) {
            return PasswordVerifyResult.WRONG_PASSWORD;
        } catch (Lambda7zException error) {
            return PasswordVerifyResult.ERROR;
        } finally {
            if (opened != null) {
                opened.close();
            }
        }
    }

    // ---- 包内 ---------------------------------------------------------------

    static void ensureLoaded() {
        if (loaded) {
            return;
        }
        synchronized (Lambda7z.class) {
            if (loaded) {
                return;
            }
            try {
                System.loadLibrary("lambda7z");
            } catch (UnsatisfiedLinkError error) {
                throw new IllegalStateException(
                        "lambda7z native library is missing for this ABI: " + error.getMessage(), error);
            }
            loaded = true;
        }
    }

    private static void requireInitialised() {
        ensureLoaded();
        if (!initialised) {
            throw new IllegalStateException("call Lambda7z.init(workDir) before opening an archive");
        }
    }

    /** 列举条目（不做密码归一化，调用方负责传 null 或真实密码）。 */
    static List<Entry> listInternal(String archivePath, String password) throws Lambda7zException {
        requireInitialised();
        try {
            return decodeEntries(nativeList(archivePath, password));
        } catch (Lambda7zException error) {
            throw translate(error);
        }
    }

    /**
     * 按原始名字节把条目内容推给 {@code sink}。
     *
     * <p>唯一的数据通道：{@code readEntry} / {@code extractTo} / {@code openEntry}
     * 都走它，区别只在 sink 是什么。
     */
    static void pump(String archivePath, String password, String rawNameHex, OutputStream sink)
            throws Lambda7zException {
        requireInitialised();
        if (rawNameHex == null || rawNameHex.isEmpty()) {
            throw new Lambda7zException(Lambda7zException.Reason.NOT_FOUND,
                    "entry has no raw name key");
        }
        try {
            nativeExtractStream(archivePath, password, rawNameHex, sink);
        } catch (Lambda7zException error) {
            throw translate(error);
        }
    }

    /**
     * 把 native 抛的基类异常细化成子类。
     *
     * <p>native 只认一个异常类（构造签名简单），分类在 Java 边界做——这样调用方
     * 能写 {@code catch (WrongPasswordException)}，不必 switch 错误码。
     */
    static Lambda7zException translate(Lambda7zException error) {
        switch (error.getReason()) {
            case WRONG_PASSWORD:
            case NEED_PASSWORD:
                return new WrongPasswordException(error.getCode(), error.getMessage());
            case NOT_FOUND:
                return new EntryNotFoundException(error.getCode(), error.getMessage(), null);
            default:
                return error;
        }
    }

    /** 把 IO 异常收敛成库自己的异常类型；已经是的不重复包装。 */
    static Lambda7zException wrap(String message, Throwable error) {
        if (error instanceof Lambda7zException) {
            return (Lambda7zException) error;
        }
        return new Lambda7zException(Lambda7zException.Reason.IO, message,
                error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage());
    }

    // ---- native 绑定 -------------------------------------------------------

    private static native String nativeEngineName();

    private static native void nativeInit(String workDir);

    // native 侧会抛 Lambda7zException；它是 checked 异常（IO 语义），所以声明里要写。
    private static native byte[] nativeList(String archivePath, String password)
            throws Lambda7zException;

    private static native void nativeExtractStream(
            String archivePath, String password, String rawNameHex, OutputStream sink)
            throws Lambda7zException;

    // ---- 记录解码 ----------------------------------------------------------
    //
    // 线上格式（一个 byte[]，避免跨 JNI 传结构体）：
    //   每条一行，行间 '\n'；字段间 '\0'
    //   index \0 path \0 size \0 folder(0/1) \0 encrypted(0/1) \0 modified 原文 \0 rawNameHex
    // `modified` 是 7-Zip `-slt` 的原样字符串（如 `2026-11-24 10:03:24.8067978`），
    // 本地墙钟、无时区，所以在这里按设备时区换算成 epoch。路径里的控制字符由
    // native 侧替换成 '_'，所以这里可以按行切。

    private static final ThreadLocal<SimpleDateFormat> MTIME_FORMAT =
            new ThreadLocal<SimpleDateFormat>() {
                @Override
                protected SimpleDateFormat initialValue() {
                    SimpleDateFormat format = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US);
                    format.setLenient(true);
                    return format;
                }
            };

    static List<Entry> decodeEntries(byte[] raw) {
        List<Entry> entries = new ArrayList<>();
        if (raw == null || raw.length == 0) {
            return entries;
        }
        int lineStart = 0;
        for (int i = 0; i <= raw.length; i++) {
            if (i < raw.length && raw[i] != '\n') {
                continue;
            }
            if (i > lineStart) {
                entries.add(decodeEntry(raw, lineStart, i));
            }
            lineStart = i + 1;
        }
        return entries;
    }

    private static Entry decodeEntry(byte[] raw, int from, int to) {
        int[] separators = new int[6];
        int found = 0;
        for (int i = from; i < to && found < 6; i++) {
            if (raw[i] == 0) {
                separators[found++] = i;
            }
        }
        if (found < 6) {
            // 字段数不对说明 native 侧和这里的版本不一致，直接暴露出来。
            throw new IllegalStateException("malformed entry record from native layer");
        }
        int index = (int) parseLong(raw, from, separators[0]);
        String path = new String(raw, separators[0] + 1, separators[1] - separators[0] - 1,
                StandardCharsets.UTF_8);
        long size = parseLong(raw, separators[1] + 1, separators[2]);
        boolean folder = separators[2] + 1 < separators[3] && raw[separators[2] + 1] == '1';
        boolean encrypted = separators[3] + 1 < separators[4] && raw[separators[3] + 1] == '1';
        long modified = parseModified(raw, separators[4] + 1, separators[5]);
        String rawNameHex = new String(raw, separators[5] + 1, to - separators[5] - 1,
                StandardCharsets.US_ASCII);
        return new Entry(index, path, size, folder, encrypted, modified, rawNameHex);
    }

    /**
     * `yyyy-MM-dd HH:mm:ss[.fffffff]`（设备本地时区）→ epoch 毫秒。
     *
     * <p>解析不了返回 -1（"未知"），不要为这个话题抛异常：时间只是展示用，某些
     * 条目确实没有 Modified。小数秒被忽略，秒级足够。
     */
    private static long parseModified(byte[] raw, int from, int to) {
        if (to <= from) {
            return -1L;
        }
        String text = new String(raw, from, to - from, StandardCharsets.UTF_8).trim();
        if (text.isEmpty()) {
            return -1L;
        }
        try {
            Date parsed = MTIME_FORMAT.get().parse(text);
            return parsed == null ? -1L : parsed.getTime();
        } catch (ParseException ignored) {
            return -1L;
        }
    }

    private static long parseLong(byte[] raw, int from, int to) {
        long value = 0;
        boolean negative = false;
        for (int i = from; i < to; i++) {
            byte b = raw[i];
            if (b == '-' && i == from) {
                negative = true;
            } else if (b >= '0' && b <= '9') {
                value = value * 10 + (b - '0');
            }
        }
        return negative ? -value : value;
    }
}
