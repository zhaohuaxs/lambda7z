// lambda7z：把 7-Zip 引擎包成可发布的 AAR。
//
// 三个版本号是「发布契约」，改之前先看消费方的配置：
//   compileSdk = 36  → AAR 元数据里的 minCompileSdk，消费方必须 ≥ 它
//   minSdk     = 24  → 清单合并要求，消费方必须 ≥ 它
//   AGP        = 9.1.0（见根工程）→ aar-metadata 里的 minAgpVersion
// 抬高任何一个都会让消费方在解析依赖阶段直接失败，而不是编译期报错。

plugins {
    id("com.android.library")
    `maven-publish`
    signing
}

val artifactGroup: String = providers.gradleProperty("GROUP").get()
val artifactVersion: String = providers.gradleProperty("VERSION_NAME").get()

android {
    namespace = "io.github.zhaohuaxs.lambda7z"
    compileSdk = 36

    defaultConfig {
        minSdk = 24
        // 消费方开 minify 时，native 方法靠这条规则活下来。
        consumerProguardFiles("consumer-rules.pro")
        ndk {
            // 与 DyLike 的 abiFilters 对齐：release 只要 arm64，debug 还要 x86_64。
            abiFilters += listOf("arm64-v8a", "x86_64")
        }
    }

    buildFeatures {
        buildConfig = false
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        jniLibs {
            useLegacyPackaging = false
        }
    }

    // 只发布 release 变体，并附带源码包（Central 的硬性要求之一）。
    publishing {
        singleVariant("release") {
            withSourcesJar()
        }
    }
}

// Javadoc 包也是 Central 的硬性要求。这个库的 API 面很小，先用占位任务：
// Central 只检查文件存在与签名，不检查内容。接入 Dokka / Javadoc 后把
// from(...) 换成真实输出即可。
val javadocStage = layout.buildDirectory.dir("javadoc-empty")
javadocStage.get().asFile.mkdirs()

val javadocJar by tasks.registering(Jar::class) {
    archiveClassifier.set("javadoc")
    from(javadocStage)
}

// AGP 在插件 apply 之后才创建 release 这个 SoftwareComponent，
// 所以发布配置必须等 afterEvaluate 才能 from(components["release"])。
afterEvaluate {
    publishing {
        publications {
            create<MavenPublication>("release") {
                groupId = artifactGroup
                artifactId = "lambda7z-android"
                version = artifactVersion
                from(components["release"])
                artifact(javadocJar)

                pom {
                    name.set("lambda7z")
                    description.set(
                        "7-Zip 26.04 archive reading for Android: list entries, " +
                            "extract one entry, verify passwords. In-process, no 7z binary."
                    )
                    url.set("https://github.com/zhaohuaxs/lambda7z")
                    licenses {
                        // 三条都要列，缺一都会让「这个 AAR 到底怎么用」变得含糊：
                        // 本项目自有的 Java/Rust 代码是 MIT；静态链进去的 7-Zip 引擎是
                        // LGPL-2.1+ 且带 unRAR 限制，整个 .so 按 LGPL 分发。
                        license {
                            name.set("MIT License")
                            url.set("https://github.com/zhaohuaxs/lambda7z/blob/main/LICENSE")
                        }
                        license {
                            name.set("GNU LGPL 2.1 or later")
                            url.set("https://www.gnu.org/licenses/old-licenses/lgpl-2.1.html")
                        }
                        license {
                            name.set("unRAR restriction")
                            url.set("https://www.rarlab.com/license.htm")
                        }
                    }
                    developers {
                        developer {
                            id.set("zhaohuaxs")
                            name.set("zhaohuaxs")
                            email.set("bjgj2014@outlook.com")
                        }
                    }
                    scm {
                        connection.set("scm:git:https://github.com/zhaohuaxs/lambda7z.git")
                        developerConnection.set("scm:git:ssh://git@github.com/zhaohuaxs/lambda7z.git")
                        url.set("https://github.com/zhaohuaxs/lambda7z")
                    }
                }
            }
        }

        repositories {
            // 先落到 build/staging（一个标准 Maven 仓库布局），再整体打包上传
            // Central Portal。这样不依赖任何第三方发布插件。
            maven {
                name = "staging"
                url = uri(rootProject.layout.buildDirectory.dir("staging"))
            }
        }
    }

    // SIGNING_KEY 未配置时签名任务自动跳过，本地 assemble 不受影响。
    signing {
        val key: String? = System.getenv("SIGNING_KEY")
        isRequired = key != null
        if (key != null) {
            useInMemoryPgpKeys(key, System.getenv("SIGNING_PASSWORD"))
        }
        sign(publishing.publications)
    }
}

// staging 是累积目录：换 groupId / 改版本号后旧产物会留着，打成的 zip 会同时带上
// 两个 namespace——Portal 会因为其中一个是未验证的 namespace 而拒绝整包。
// 所以每次重新发布前先清空。
val cleanStaging by tasks.registering(Delete::class) {
    delete(rootProject.layout.buildDirectory.dir("staging"))
}

tasks.matching { it.name == "publishAllPublicationsToStagingRepository" }.configureEach {
    dependsOn(cleanStaging)
}

// Central Portal 要的是一个 zip 包，内部路径就是 maven 布局（io/github/...）。
val bundleForCentral by tasks.registering(Zip::class) {
    dependsOn("publishAllPublicationsToStagingRepository")
    from(rootProject.layout.buildDirectory.dir("staging"))
    archiveFileName.set("lambda7z-android-${artifactVersion}.zip")
    destinationDirectory.set(rootProject.layout.buildDirectory.dir("bundle"))
}

// 也可以直接发到本机 ~/.m2，给同机的消费方做联调。
tasks.register("publishToLocal") {
    dependsOn("publishReleasePublicationToMavenLocal")
}
