// 发布专用工程：只产出 lambda7z 这个 AAR，不参与 Bern 的构建。
//
// 独立的 settings 意味着这里的 AGP / Gradle 版本可以和 Lambda 主体解耦：
// 消费方（DyLike）在 AGP 9.1.0 / compileSdk 36 / minSdk 24 上，所以这里全部
// 钉在不高过它的版本上。抬高任何一个都会让 AAR 被消费方拒绝（见 README）。

pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "lambda7z-publish"
include(":lambda7z")
