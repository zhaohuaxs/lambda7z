package io.github.zhaohuaxs.lambda7z;

import java.util.Objects;

/**
 * 归档里的一项（文件、目录或链接）。
 *
 * <p>不可变、可安全跨线程。除 {@link #getIndex()} / {@link #getRawNameHex()} 外，
 * 字段语义与 7-Zip 的条目属性一致。
 */
public final class Entry {

    private final int index;
    private final String path;
    private final long size;
    private final boolean directory;
    private final boolean encrypted;
    private final long modifiedEpochMillis;
    private final String rawNameHex;

    Entry(int index, String path, long size, boolean directory, boolean encrypted,
          long modifiedEpochMillis, String rawNameHex) {
        this.index = index;
        this.path = path;
        this.size = size;
        this.directory = directory;
        this.encrypted = encrypted;
        this.modifiedEpochMillis = modifiedEpochMillis;
        this.rawNameHex = rawNameHex;
    }

    /** 在归档里的序号（从 0 开始），与 {@link Archive#getEntries()} 的顺序一致。 */
    public int getIndex() {
        return index;
    }

    /** 归档内路径，`/` 分隔，已按归档的编码解码成可显示的字符串。 */
    public String getPath() {
        return path;
    }

    /** 解压后的字节数；目录为 0。 */
    public long getSize() {
        return size;
    }

    public boolean isDirectory() {
        return directory;
    }

    /** {@link #isDirectory()} 的别名，沿用 7-Zip 的 `folder` 术语。 */
    public boolean isFolder() {
        return directory;
    }

    public boolean isEncrypted() {
        return encrypted;
    }

    /**
     * 修改时间（epoch 毫秒）；{@link #hasModifiedTime()} 为 false 时返回 -1。
     *
     * <p>不用 0 当"未知"：1970-01-01 是合法时间，用 0 会把未知和纪元撞在一起。
     * 另外引擎给的是**本地墙钟时间**、不带时区，这里按设备默认时区换算，归档与设备
     * 不在同一时区时会偏——这是格式本身的限制。
     */
    public long getModifiedEpochMillis() {
        return modifiedEpochMillis;
    }

    /** 归档里是否带了这个条目的修改时间。 */
    public boolean hasModifiedTime() {
        return modifiedEpochMillis >= 0;
    }

    /**
     * 解码**之前**的原始名字节（小写十六进制，空串表示未知）。
     *
     * <p>这是跨编码检测版本稳定的 key：{@link #getPath()} 依赖引擎猜出来的编码，
     * 检测器换版本后同一个归档可能给出不同字符串，而这个值不会变。持久化记录应该
     * 存它，而不是 {@link #getPath()}。
     */
    public String getRawNameHex() {
        return rawNameHex;
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof Entry)) {
            return false;
        }
        Entry that = (Entry) other;
        return index == that.index
                && size == that.size
                && directory == that.directory
                && encrypted == that.encrypted
                && modifiedEpochMillis == that.modifiedEpochMillis
                && path.equals(that.path)
                && rawNameHex.equals(that.rawNameHex);
    }

    @Override
    public int hashCode() {
        return Objects.hash(index, path, size, directory, encrypted, modifiedEpochMillis, rawNameHex);
    }

    @Override
    public String toString() {
        return "Entry{" + index + ": " + path + ", size=" + size
                + (directory ? ", dir" : "")
                + (encrypted ? ", encrypted" : "")
                + ", mtime=" + (hasModifiedTime() ? modifiedEpochMillis : "unknown") + '}';
    }
}
