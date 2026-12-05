# upstream/sevenzip-src —— 7-Zip 引擎的 Rust 封装
#
# 这段代码与 `zhaohuaxs/lambda` 主仓库里的 `sevenzip-src` 同源，按 commit 对齐复制
# 过来（vendored）。之所以在这里再放一份而不是用 git 依赖，是为了让本仓库能独立
# 构建：`liblambda7z.so` 和它的源码必须能被同一次 `git clone` 拿到，这是 LGPL
# 对「可获取、可重建」的硬要求，也免去发布时依赖另一个仓库的推送状态。
#
# 结构：
#   sevenzip-src/        Rust 封装（MIT）：list / stream_entry_raw / create
#   sevenzip-src/vendor/7zsrc/   7-Zip 26.06 官方源码，编译时由 build.rs 引入
#
# 授权：
#   - Rust 封装部分：MIT（见仓库根 LICENSE）
#   - vendor/7zsrc：LGPL-2.1+ 为主，`CPP/7zip/Compress/Rar*` 另带 unRAR 限制，
#     少数文件是 BSD-2/BSD-3 或 public domain，逐条见
#     `vendor/7zsrc/DOC/License.txt`
#     完整文本已随 AAR 分发（lambda7z/src/main/resources/META-INF/）
#
# 同步方式：从 lambda 主仓库复制时排除 target/，其余原样覆盖；改动请先在上游做，
# 再复制过来，避免两边各自演化。
