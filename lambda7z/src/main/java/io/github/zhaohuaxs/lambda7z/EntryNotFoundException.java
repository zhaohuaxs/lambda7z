package io.github.zhaohuaxs.lambda7z;

/**
 * 请求的条目在归档里不存在（或名字无法匹配到任何条目）。
 *
 * <p>单独成子类，是为了让"回退匹配也没找到"能和"归档损坏"区分开——前者通常意味着
 * 持久化记录过期，重新扫描即可；后者要提示用户换包。
 */
public final class EntryNotFoundException extends Lambda7zException {

    private final String entryName;

    public EntryNotFoundException(int code, String message, String entryName) {
        super(code, message);
        this.entryName = entryName;
    }

    public EntryNotFoundException(String entryName) {
        super(Reason.NOT_FOUND, "entry not found: " + entryName);
        this.entryName = entryName;
    }

    /** 调用方请求的条目名（可能是 name / rawNameHex / title 中的一种）。 */
    public String getEntryName() {
        return entryName;
    }
}
