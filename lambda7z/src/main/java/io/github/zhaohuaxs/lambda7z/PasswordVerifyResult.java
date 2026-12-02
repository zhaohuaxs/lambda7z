package io.github.zhaohuaxs.lambda7z;

/** {@link Archive#verifyPassword(String)} 的结果。 */
public enum PasswordVerifyResult {
    /** 密码可用（或归档本来就没加密）。 */
    VALID,
    /** 密码不对。 */
    WRONG_PASSWORD,
    /** 归档用了引擎不认识的方法，无法判断密码对错。 */
    UNSUPPORTED_METHOD,
    /** 归档里没有可用来试解的非目录条目。 */
    ENTRY_NOT_FOUND,
    /** 归档打不开（损坏、权限、格式不支持）。 */
    ERROR
}
