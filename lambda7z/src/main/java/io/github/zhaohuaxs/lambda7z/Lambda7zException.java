package io.github.zhaohuaxs.lambda7z;

import java.io.IOException;

/**
 * 归档操作失败。
 *
 * <p>继承 {@link IOException}：读归档本质是 IO，调用方不该像 RuntimeException 那样
 * 静默穿过——也不该被迫 catch 一次根本不会失败的调用，所以只在这类操作上声明。
 *
 * <p><b>按 {@link #getReason()} 分支（或用子类 catch），不要匹配 message 文本。</b>
 * message 是给人看的英文短句；引擎原文放在 {@link #getEngineMessage()}，仅供排障。
 */
public class Lambda7zException extends IOException {

    /** 与 native 返回码一一对应。新代码请用枚举分支，数字只为日志与兼容保留。 */
    public static final int WRONG_PASSWORD = 1;
    public static final int UNSUPPORTED_METHOD = 2;
    public static final int NOT_FOUND = 3;
    public static final int DATA_ERROR = 4;
    public static final int IO = 5;
    public static final int NEED_PASSWORD = 6;

    public enum Reason {
        /** 给了密码但仍解不开。 */
        WRONG_PASSWORD,
        /** 归档头加密，且没有给密码。 */
        NEED_PASSWORD,
        /** 压缩方法不受支持。 */
        UNSUPPORTED_METHOD,
        /** 条目或归档不存在。 */
        NOT_FOUND,
        /** 归档损坏或数据校验失败。 */
        DATA_ERROR,
        /** 文件读写失败。 */
        IO
    }

    private final int code;
    private final Reason reason;
    private final String engineMessage;

    /** native 侧用这个构造：{@code code} 决定 reason。 */
    public Lambda7zException(int code, String message) {
        this(code, message, null);
    }

    public Lambda7zException(int code, String message, String engineMessage) {
        super(message);
        this.code = code;
        this.reason = reasonOf(code);
        this.engineMessage = engineMessage;
    }

    public Lambda7zException(Reason reason, String message) {
        this(reason, message, null);
    }

    public Lambda7zException(Reason reason, String message, String engineMessage) {
        super(message);
        this.code = codeOf(reason);
        this.reason = reason;
        this.engineMessage = engineMessage;
    }

    /** 数字错误码；分支请用 {@link #getReason()}。 */
    public int getCode() {
        return code;
    }

    public Reason getReason() {
        return reason;
    }

    /**
     * 引擎的原始文本（7-Zip 的 stderr 摘要，可能是中文）。
     *
     * <p>只给日志和工单用，不要拿它做分支判断。
     */
    public String getEngineMessage() {
        return engineMessage;
    }

    public static Reason reasonOf(int code) {
        switch (code) {
            case WRONG_PASSWORD:
                return Reason.WRONG_PASSWORD;
            case UNSUPPORTED_METHOD:
                return Reason.UNSUPPORTED_METHOD;
            case NOT_FOUND:
                return Reason.NOT_FOUND;
            case IO:
                return Reason.IO;
            case NEED_PASSWORD:
                return Reason.NEED_PASSWORD;
            case DATA_ERROR:
            default:
                return Reason.DATA_ERROR;
        }
    }

    public static int codeOf(Reason reason) {
        switch (reason) {
            case WRONG_PASSWORD:
                return WRONG_PASSWORD;
            case UNSUPPORTED_METHOD:
                return UNSUPPORTED_METHOD;
            case NOT_FOUND:
                return NOT_FOUND;
            case IO:
                return IO;
            case NEED_PASSWORD:
                return NEED_PASSWORD;
            case DATA_ERROR:
            default:
                return DATA_ERROR;
        }
    }
}
