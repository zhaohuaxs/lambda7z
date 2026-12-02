# lambda7z 的 consumer rules：随 AAR 一起进消费方的 R8。
#
# 绑定方式是 JNI_OnLoad + RegisterNatives，不依赖名字修饰——但注册时要按名字找到
# 这些方法，名字被改掉就注册失败。所以这一条必须保留。
-keepclasseswithmembernames class io.github.zhaohuaxs.lambda7z.** {
    native <methods>;
}

# JNI_OnLoad 里的 FindClass 按全名查入口类；它同时是所有 native 方法的宿主。
-keep class io.github.zhaohuaxs.lambda7z.Lambda7z {
    <methods>;
}

# native 侧按全名抛异常，类名不能改也不能裁。
-keep class io.github.zhaohuaxs.lambda7z.Lambda7zException { *; }
-keep class io.github.zhaohuaxs.lambda7z.WrongPasswordException { *; }
-keep class io.github.zhaohuaxs.lambda7z.EntryNotFoundException { *; }

# 其余公开 API 只保证不改名（不阻止裁剪：没人用就该被裁掉）。
-keepnames class io.github.zhaohuaxs.lambda7z.Archive { *; }
-keepnames class io.github.zhaohuaxs.lambda7z.Entry { *; }
-keepnames class io.github.zhaohuaxs.lambda7z.PasswordVerifyResult { *; }
