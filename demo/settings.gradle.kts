// 消费方 demo：独立工程，**只**通过 mavenLocal 里的 AAR 依赖 lambda7z，
// 不引用 :lambda7z 工程，也不链接任何 native 源码。
// 这样才验得到真实链路上最容易坏的东西：jniLibs 是否进包、16 KB 是否对齐、
// consumer-rules 是否生效、JNI_OnLoad 能否注册成功。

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
        // 顺序有意义：先本机，才能用到刚 publishToMavenLocal 的版本。
        mavenLocal()
        google()
        mavenCentral()
    }
}

rootProject.name = "lambda7z-demo"
include(":app")
