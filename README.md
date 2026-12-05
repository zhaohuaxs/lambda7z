# lambda7z —— 7-Zip 引擎的 Android 封装

把 7-Zip 引擎包成一个可发布的 Android 库：进程内解析归档，不装 7z 二进制、不起子进程。
**这个工程不参与 Bern 的构建**：`bern build` 不会碰它，它也不会碰 `libbern_app.so`。

## 目录

```
lambda7z/
├── settings.gradle.kts          独立工程（AGP 版本与 Lambda 主体解耦）
├── build.gradle.kts             插件版本：com.android.library 9.1.0
├── gradle.properties            GROUP=io.github.zhaohuaxs / VERSION_NAME
├── rust-toolchain.toml          锁 1.99.0（x86_64 target 也要装在这个工具链上）
├── lambda7z/                    ← 被发布的库模块
│   ├── build.gradle.kts         版本钉子 + maven-publish + staging 仓库
│   ├── consumer-rules.pro       R8 keep（消费方开 minify 时必须）
│   └── src/main/
│       ├── AndroidManifest.xml  空清单
│       ├── java/io/github/zhaohuaxs/lambda7z/
│       │   ├── Lambda7z.java           入口：init / open / canOpen
│       │   ├── Archive.java            会话：条目表 + 三种读取方式
│       │   ├── Entry.java              条目（不可变）
│       │   ├── Lambda7zException.java  异常基类（checked）
│       │   ├── WrongPasswordException.java
│       │   ├── EntryNotFoundException.java
│       │   ├── PasswordVerifyResult.java
│       │   └── StreamPipe.java         流式通道（包内）
│       ├── resources/META-INF/  三份上游许可 + THIRD-PARTY-NOTICES
│       └── jniLibs/<abi>/liblambda7z.so
├── rust/lambda7z-jni/           ← JNI 薄壳（独立 workspace）
├── upstream/sevenzip-src/       ← vendored 的 7-Zip 封装 + vendor/7zsrc（13 MB）
└── scripts/build-so.sh          编 .so 并放进 jniLibs
```

## 用法

```kotlin
// Application.onCreate
Lambda7z.init(cacheDir)                       // 幂等；引擎要往这里写日志

try (Archive archive = Lambda7z.open(file, password)) {
    for (entry in archive.getEntries()) {     // 只解析一次头
        if (entry.isDirectory) continue
        archive.openEntry(entry).use { input ->
            FileOutputStream(target).use { input.copyTo(it) }   // 流式，内存与大小无关
        }
    }
}
```

三种读取方式，按需要选：

| 方法 | 内存 | 适用 |
|---|---|---|
| `archive.openEntry(entry)` | O(256 KB)，后台线程解压 | 大文件、要边解边处理 |
| `archive.extractTo(entry, file)` | O(256 KB)，先写 `.part` 再改名 | 落盘（要么完整要么没有） |
| `archive.readEntry(entry)` | O(条目大小) | 小文件、要 `byte[]` |

### API 面

| 类 | 成员 |
|---|---|
| `Lambda7z` | `API_VERSION`、`init(File)`、`engineName()`、`open(File[, String])`、`canOpen(File)`、`list(File, String)`、`isEncrypted(File)`、`verifyPassword(File, String)` |
| `Archive` | `getFile()`、`getPassword()`、`getEntries()`、`isEncrypted()`、`verifyPassword(String)`、`findEntry(...)`、`openEntry(Entry)`、`readEntry(Entry)`、`extractTo(Entry, File)`、`close()` |
| `Entry` | `getIndex()`、`getPath()`、`getSize()`、`isDirectory()`、`isEncrypted()`、`hasModifiedTime()`、`getModifiedEpochMillis()`、`getRawNameHex()` |

### 错误处理

异常是 **checked** 的（`Lambda7zException extends IOException`），按子类分派：

```kotlin
try {
    Lambda7z.open(file, password).use { ... }
} catch (e: WrongPasswordException) {
    // 弹密码框——"要密码"是正常分支，不该和"文件坏了"混在一起
} catch (e: EntryNotFoundException) {
    // 持久化记录过期，重新扫描
} catch (e: Lambda7zException) {
    when (e.reason) { ... }        // 细分不到子类时用 reason 枚举
}
```

`e.message` 是英文短句；`e.engineMessage` 是引擎原文（可能是中文），**只给日志用**。

### 两个容易踩的点

**1. 名字匹配在库内部消化了。** 7-Zip 在 POSIX 上内部保存的是归档里的**原始字节**，
用解码后的字符串去提取，GBK/Big5/Shift-JIS 归档一个都匹配不上（早期版本还会静默返回
0 字节）。所以 `Archive` 的读取方法都吃 `Entry` 而不是字符串，内部用 `rawNameHex`
定位——调用方不需要知道这件事。要按"名字"找条目用 `findEntry(name)`，它的回退链是
raw → 名称精确 → 忽略大小写空白 → 序号 → 旧标题。

**2. 时间用 -1 表示未知。** `getModifiedEpochMillis()` 在 `hasModifiedTime()` 为 false
时返回 -1，不是 0——1970-01-01 是合法时间，用 0 会撞车。另外引擎给的是本地墙钟、
不带时区，这里按设备默认时区换算，归档与设备不在同一时区时会偏。

## 三个版本号是发布契约

| 项 | 值 | 抬高会怎样 |
|---|---|---|
| `compileSdk` | 36 | AAR 元数据写 `minCompileSdk=36`，消费方 compileSdk 更低时**解析依赖就失败** |
| `minSdk` | 24 | 清单合并失败：`uses-sdk:minSdkVersion 24 cannot be smaller than 26` |
| AGP | 9.1.0 | 实测**不卡**消费方（见下），但还是别乱升：AGP 新特性会把 `minAndroidGradlePluginVersion` 抬上去 |

消费方（DyLike）当前是 compileSdk 36 / minSdk 24 / AGP 9.1.0，所以前两个值只能降不能升。
**不要用 `bern eject` 出来的配置**：那是 AGP 9.3.3 / compileSdk 37 / minSdk 26，
后两项直接越界。

实测的 `aar-metadata.properties`：

```
aarFormatVersion=1.0
minCompileSdk=36
minCompileSdkExtension=0
minAndroidGradlePluginVersion=1.0.0
```

也就是说：**卡消费方的是 compileSdk 与 minSdk，不是 AGP**。

## 纯 Java 也要处理 kotlin-stdlib

AGP 9 会给**任何** library 模块（包括纯 Java 的）写入一条
`org.jetbrains.kotlin:kotlin-stdlib` 的 `compile` 依赖，进而出现在 POM 和 `.module` 里。
`gradle.properties` 里的 `android.builtInKotlin=false` 可以关掉它。

## 快速开始

```bash
export ANDROID_NDK_HOME=<ndk>          # 28.2.13676358
export ANDROID_HOME=<android-sdk>

# 1. 编 native 库（两个 ABI）
#    x86_64 首次需要：rustup target add x86_64-linux-android --toolchain 1.99.0
#    （要装到 rust-toolchain.toml 锁定的那个工具链上，装到 stable 会报
#      "can't find crate for `core`"）
./scripts/build-so.sh arm64-v8a x86_64

# 2. 出 AAR
./gradlew :lambda7z:assembleRelease

# 3. 落到本地 maven（消费方临时联调用）
./gradlew :lambda7z:publishReleasePublicationToMavenLocal
```

## 发到 Maven Central

```bash
export SIGNING_KEY="$(cat private-key.asc)"   # ASCII armor 的私钥
export SIGNING_PASSWORD=<passphrase>
./gradlew :lambda7z:bundleForCentral
#    -> build/staging/  标准 maven 布局（io/github/zhaohuaxs/...）
#    -> build/bundle/lambda7z-android-<version>.zip
```

`bundleForCentral` 会先清空 `build/staging`（`cleanStaging` 任务）。这一步不能省：
staging 是累积目录，换 groupId 或改版本后旧产物会留着，打出的 zip 会同时包含两个
namespace，Portal 会以「namespace 未验证」拒绝整包——而且报错指向的是旧坐标，很难一眼看出。

然后把这个 zip 上传到 central.sonatype.com 的 Publishing API（或网页上传）。
没有第三方发布插件：`maven-publish` + `signing` 产出的就是 Central 要的形态
（aar / pom / sources / javadoc 各一份 + `.asc`）。

坐标已经定死，不需要再改：

| 项 | 值 |
|---|---|
| groupId | `io.github.zhaohuaxs`（对应 GitHub 用户名 `zhaohuaxs`，Portal 登录即验证） |
| artifactId | `lambda7z-android` |
| Java 包名 / namespace | `io.github.zhaohuaxs.lambda7z` |
| 源码与 SCM | `https://github.com/zhaohuaxs/lambda7z` |

**groupId 一旦发布就改不了**（版本不可覆盖，换 groupId 等于换一个库），所以改用户名或迁组织
之前先想清楚。改包名要同时动四处：`build.gradle.kts` 的 `namespace`、8 个 Java 文件的
`package`、`rust/lambda7z-jni/src/lib.rs` 的两个 `FindClass` 常量、`consumer-rules.pro`。

## 与 lambda 主仓库的关系

`zhaohuaxs/lambda` 是用 Bern 写的跨平台解压应用；`zhaohuaxs/lambda7z` 是从它里面抽出来的
7-Zip 引擎 Android 封装。两者职责不同，源码不要混在一起——应用会随功能变，库的 API 要稳定。

| 仓库 | 内容 | 产物 |
|---|---|---|
| `lambda` | Bern DSL + Rust 核心 + `sevenzip-src` | Windows / Android 应用 |
| `lambda7z` | 本工程：Gradle + Java facade + JNI crate + demo | `lambda7z-android` AAR |

仓库结构：

```
lambda7z/
├── settings.gradle.kts / build.gradle.kts / gradle.properties
├── lambda7z/                     AAR 模块（Java facade + jniLibs + consumer-rules）
├── rust/lambda7z-jni/            JNI 薄壳 crate
├── scripts/build-so.sh
├── demo/                         独立消费方验证工程
├── upstream/sevenzip-src/        Rust 封装 + vendor/7zsrc（13 MB）
├── LICENSE                       MIT
└── README.md
```

### `sevenzip-src` 怎么处理

两条路，选一条：

**A. 自包含（0.1.0 用这条）** —— 把 `sevenzip-src/` 整个复制到 `upstream/`，
`rust/lambda7z-jni/Cargo.toml` 继续用 path 依赖：

```toml
sevenzip-src = { path = "../../upstream/sevenzip-src" }
```

源码和 `.so` 在同一个仓库里，LGPL 的「可获取、可重建」最直接，构建也不依赖网络。
代价是跟 `lambda` 里那份形成两份副本，改引擎时要同步。

**B. 单一真相源（后续再做）** —— 把 `sevenzip-src` 拆成独立仓库，两边都按 commit 引用：

```toml
sevenzip-src = { git = "https://github.com/zhaohuaxs/lambda", rev = "<commit>" }
```

Cargo 能从 workspace 里解析到这个成员（已验证仓库里 1294 个 7z 源文件都已提交）。
但这样库的构建依赖应用仓库的推送状态，改引擎要 bump rev 再发版。

推荐顺序：0.1.0 用 A 把发布跑通，等引擎不再频繁改时再迁 B。

### 与 `lambda` 的同步

`upstream/sevenzip-src` 是按 commit 对齐复制过来的副本，不是 submodule。
当前对齐 `lambda` 主仓库 commit `11b5e71`（7-Zip 26.06，2026-12-04）。改引擎时：

1. 先在 `lambda` 主仓库改 `sevenzip-src` 并跑通它的测试；
2. 把 `sevenzip-src/`（排除 `target/`）覆盖到 `upstream/sevenzip-src/`；
3. 在本仓库重跑 `scripts/build-so.sh` 与 `bundleForCentral`；
4. 提交时在 message 里写清对齐的上游 commit。

反过来，本仓库不直接改 `upstream/`——那样两边会各自演化，下次同步就冲突。

### 迁移状态

`lambda` 主仓库已在 commit `11b5e71` 合并 `sevenzip-src/src/lib.rs`、`build.rs`
的三处修复（原始字节提取、`Attributes = D` 目录识别、`raw_name`），并把引擎升级到
7-Zip 26.06。本仓库的 `upstream/sevenzip-src` 已按该 commit 同步。

## 消费方怎么接

```kotlin
// libs.versions.toml
lambda7z = "io.github.zhaohuaxs:lambda7z-android:0.1.0"

// comm-archive/build.gradle.kts
api(libs.lambda7z)
```

`dy-player` 已有 `packaging.jniLibs.pickFirsts` 覆盖四个 ABI 的 `libc++_shared.so`，
所以两端各带一份也不会报重复文件。`scripts/build-so.sh` 默认**打包**
`libc++_shared.so`（否则没有自带 C++ runtime 的消费方会在 dlopen 时崩）；
不想让 AAR 带它时用 `WITH_LIBCXX=0`。

## 已验证 / 未验证

本机实测（Windows，NDK 28.2，Gradle 9.5.1，AGP 9.1.0，JDK 21；消费方 MIX 2S / API 29）：

| 环节 | 结果 |
|---|---|
| `build-so.sh arm64-v8a x86_64` | ✅ 两个 ABI 各 ~6 MB，`LOAD` 段均 `Align=0x4000` |
| AAR 体积 | ✅ 5.5 MB（双 ABI，含 strip 后的 `libc++_shared.so`） |
| AAR 元数据 | ✅ `minCompileSdk=36` / `minAndroidGradlePluginVersion=1.0.0` |
| 清单 | ✅ `<uses-sdk android:minSdkVersion="24" />` |
| 发布 / 打包 | ✅ staging 全量产物 + `bundleForCentral`；无 `SIGNING_KEY` 时签名 SKIPPED |
| 消费方解析 | ✅ demo 只写坐标即可编译、装包、运行 |
| R8 | ✅ release 包（`isMinifyEnabled=true`）里类名与 native 方法都活着 |
| 真实样本（20 个） | ✅ zip / 7z / rar4 / rar5 固实包全部能列、能取 |
| 三种读取方式 | ✅ `readEntry` / `openEntry` / `extractTo` 在同一批样本上字节数完全一致 |
| 大文件 | ✅ 52 MB 固实 rar 里的 25 MB 条目三种方式都成功 |
| 老编码 | ✅ GBK / Big5 / SJIS / CP437 / CP1252 / EUC-KR 六种样本都能取 |
| 密码判定 | ✅ 加密 zip(1234) / 7z(123) / rar 三种容器判定一致；未加密归档 `verify(任意)=VALID` |
| 头加密 | ✅ `open()` 阶段就抛 `WrongPasswordException`，不是等到取条目 |
| 会话语义 | ✅ `close()` 之后再调用抛 `IllegalStateException` |
| 错误分类 | ✅ 不存在的归档 → `IO`；条目匹配失败 → `EntryNotFoundException` |
| 坐标迁移 | ✅ 改为 `io.github.zhaohuaxs` 后重编，MIX 2S 上 70 项回归全过、零崩溃 |
| 仓库拆分 | ✅ 从 lambda 主仓库抽出后，两处改动（path 依赖指向 `upstream/`、workspace 根）冷编译双 ABI 均通过 |
| 合规文件 | ✅ AAR 的 `classes.jar` 内含 `META-INF/LICENSE-7zip.txt` / `LICENSE-LGPL-2.1.txt` / `LICENSE-unRAR.txt` / `THIRD-PARTY-NOTICES.txt` |

尚未验证：GPG 签名与 Central 上传；x86_64 只验到能编、能进 AAR、对齐正确，没在模拟器上真跑。

## 已知限制

- **每次提取都重新解析头**：`Archive` 缓存了条目表（省掉重复的 `list`），但每次取内容
  仍是独立的一次引擎调用。大归档上单次 150–400 ms，可接受但不适合高频小读。
  真要句柄常驻得自己包 `IInArchive`，那是重走 JBinding 那条路，不值得。
- **目录识别**：7-Zip 对某些目录只写 `Attributes = D`、不写 `Folder` 行，`parse_slt`
  已按 Attributes 兜底（改在 `sevenzip-src/src/lib.rs`，与 Lambda 主体共用）。
- **错误码靠文本反推**：`sevenzip_src::Error` 是中文 String，`classify()` 靠措辞映射。
  等它结构化之后应改成直接取 kind。`UNSUPPORTED_METHOD` 目前没有样本能触发，
  是照 7-Zip 的措辞预先映射的。
- **单线程解压**：native 侧一把全局锁，多线程并发只会排队。
- `-javadoc.jar` 是占位空包：Central 只校验存在与签名，接入 Dokka 后替换。
- **没有创建归档的能力**：`sevenzip-src` 的 `create` 没暴露，这一版只做读取。

## 许可

**本仓库自有代码是 MIT**（Java facade、JNI 桥、Rust 封装），文本见根目录 `LICENSE`。

`upstream/sevenzip-src/vendor/7zsrc` 是 7-Zip 26.06 官方源码，授权是**混合**的：
主体 LGPL-2.1+，`CPP/7zip/Compress/Rar*` 另带 unRAR 限制，少数文件是 BSD-2/BSD-3
或 public domain，逐条见 `vendor/7zsrc/DOC/License.txt`。

发布的 AAR 把这份引擎静态链进了 `liblambda7z.so`，所以**分发 AAR 时要按 LGPL-2.1+ 走**：
四份许可文本随包进 `classes.jar` 的 `META-INF/`，源码就是本仓库。LGPL 要求的
「可替换」由动态加载满足——用 `scripts/build-so.sh` 从本仓库重建同名 `.so` 即可替换，
不需要重新链接任何应用。

因此 GitHub 仓库页的侧栏会显示 MIT（读的是根目录 `LICENSE`），那描述的是自有代码；
它不是「整个 AAR 可以按 MIT 用」的意思。对 AAR 的消费方，生效的是 LGPL + unRAR。
