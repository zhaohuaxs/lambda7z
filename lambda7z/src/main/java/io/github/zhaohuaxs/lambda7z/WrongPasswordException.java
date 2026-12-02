package io.github.zhaohuaxs.lambda7z;

/**
 * 归档需要密码，而给出的密码不对（或根本没给）。
 *
 * <p>分开成子类，是因为"要密码"在 UI 里是正常分支（弹输入框），不该和"文件损坏"
 * 混在同一个 catch 里。
 */
public final class WrongPasswordException extends Lambda7zException {

    public WrongPasswordException(int code, String message) {
        super(code, message);
    }

    public WrongPasswordException(String message) {
        super(Reason.WRONG_PASSWORD, message);
    }
}
