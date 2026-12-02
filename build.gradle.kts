// 根工程：只声明插件版本，不 apply。
//
// com.android.library 的版本是发布契约的一部分：AGP 会把自己的版本写进 AAR 的
// aar-metadata.properties（minAgpVersion），比消费方低才能被接受。
// 9.1.0 是 DyLike 当前使用的版本；要升这里，必须同步升消费方。

plugins {
    id("com.android.library") version "9.1.0" apply false
}
