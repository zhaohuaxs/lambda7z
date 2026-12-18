#!/usr/bin/env bash
# 出一份可直接上传 central.sonatype.com 的 bundle（含 .asc 签名）。
#
# 前置：
#   1. 本机已有 GPG 密钥，且公钥已上传到 keyserver
#   2. 能找到 Android SDK
#
# 用法：
#   bash scripts/release.sh                  # 自动找 SDK
#   bash scripts/release.sh D:/path/to/sdk   # 显式指定
set -euo pipefail
cd "$(dirname "$0")/.."

fail() { echo "错误：$*" >&2; exit 1; }

# 在 PowerShell / cmd 里直接敲 `bash`，Windows 会解析到 C:\Windows\System32\bash.exe
# （WSL 的 Linux bash）。它读不到 Windows 的 ~/.gnupg 和 Android SDK，但报出来的
# 却是「没有 GPG 密钥 / 找不到 SDK」，很误导。Git Bash 下 uname -s 是 MINGW*/MSYS*。
case "$(uname -s 2>/dev/null || echo unknown)" in
    MINGW*|MSYS*|CYGWIN*) ;;
    *)
        fail "当前 bash 不是 Git Bash（uname -s = $(uname -s 2>/dev/null || echo unknown)）。
用 WSL / Linux 的 bash 跑时，Windows 的 GPG 密钥（%USERPROFILE%\\.gnupg）和 SDK 都读不到。

请改用 Git Bash：开始菜单搜索 Git Bash，cd 到仓库后执行同一条命令；
在 PowerShell / cmd 里则要显式指定 Git 自带的 bash：
    & \"<Git 安装目录>/bin/bash.exe\" ./scripts/release.sh \"D:/Devs/android_sdk\"" ;;
esac

# SDK 路径统一成 Windows 正斜杠形式（D:/...）。反斜杠在传给 Java 时容易被当成
# 转义；MSYS 的 /d/... 形式 Java 又不认。cygpath -m 两种输入都能归一。
norm_path() {
    if command -v cygpath >/dev/null 2>&1; then
        cygpath -m "$1" 2>/dev/null || printf '%s' "$1"
    else
        printf '%s' "$1" | sed 's|\\|/|g'
    fi
}

# 一个目录要能当 SDK 用，至少要有 platforms/ 或 ndk/，光判断存在不够——
# ANDROID_SDK_HOME 在 Android Studio 那儿指的是「SDK 的父目录」，经常被误设。
looks_like_sdk() {
    [ -d "$1" ] && { [ -d "$1/platforms" ] || [ -d "$1/ndk" ] || [ -d "$1/build-tools" ]; }
}

detect_sdk() {
    local cand label
    # 1) 命令行参数
    if [ "${1:-}" != "" ]; then
        printf '%s\n' "$(norm_path "$1")"
        return 0
    fi

    # 2) 环境变量。注意 ANDROID_SDK_HOME 语义不同，放在最后且只当目录结构对得上才用。
    for label in ANDROID_HOME ANDROID_SDK_ROOT ANDROID_SDK; do
        eval "cand=\${$label:-}"
        [ -n "$cand" ] || continue
        cand="$(norm_path "$cand")"
        if looks_like_sdk "$cand"; then
            echo "SDK 来自 $label = $cand" >&2
            printf '%s\n' "$cand"
            return 0
        fi
        echo "SDK 候选 $label=$cand 不是有效的 SDK 目录（缺 platforms/ 或 ndk/）" >&2
    done

    # 3) local.properties（Gradle 用的就是它，Java properties 里的反斜杠要还原）
    if [ -f local.properties ]; then
        cand="$(sed -n 's/^sdk\.dir=//p' local.properties | head -1 | sed 's/\\\\/\\/g; s/\\:/:/g; s|\\|/|g')"
        if [ -n "$cand" ] && looks_like_sdk "$cand"; then
            echo "SDK 来自 local.properties = $cand" >&2
            printf '%s\n' "$cand"
            return 0
        fi
    fi

    # 4) 常见安装位置
    for cand in "${LOCALAPPDATA:-}/Android/Sdk" "$HOME/Android/Sdk"; do
        if looks_like_sdk "$cand"; then
            echo "SDK 来自默认位置 = $cand" >&2
            printf '%s\n' "$cand"
            return 0
        fi
    done

    return 1
}

SDK="$(detect_sdk "${1:-}")" || fail "找不到 Android SDK。任选一种：
    bash scripts/release.sh D:/Devs/android_sdk        # 直接给路径
    export ANDROID_HOME=D:/Devs/android_sdk            # 或者在本终端 export 后再跑

注意：在系统属性里改完环境变量后，已经开着的终端不会自动刷新，要重开一个。
查当前终端看到的值：echo \"\$ANDROID_HOME\""

export ANDROID_HOME="$SDK"
export ANDROID_SDK_ROOT="$SDK"
echo "ANDROID_HOME=$ANDROID_HOME"

# 多把私钥时默认取第一把；用 SIGNING_KEY_ID=<keyid> 可显式指定。
KEY_ID="${SIGNING_KEY_ID:-$(gpg --list-secret-keys --with-colons 2>/dev/null | awk -F: '/^sec:/{print $5; exit}')}"
if [ -z "$KEY_ID" ]; then
    # 失败时把「用的哪个 gpg、看的哪个目录」打出来，免得只看到一句「没有密钥」。
    {
        echo "诊断：gpg=$(command -v gpg || echo 未找到)"
        command -v gpg >/dev/null 2>&1 && echo "      $(gpg --version 2>/dev/null | head -1)"
        if [ -d "$HOME/.gnupg" ]; then d="存在"; else d="不存在"; fi
        echo "      HOME=$HOME  GNUPGHOME=${GNUPGHOME:-未设置}  ~/.gnupg=$d"
    } >&2
    fail "本机没有 GPG 密钥。先生成：
    gpg --full-generate-key          # RSA and RSA，4096，有效期 2y
    gpg --keyserver keyserver.ubuntu.com --send-keys <KEY_ID>

公钥必须上传，否则 Portal 校验时拉不到，签名会一致失败。
（若密钥其实存在，先对照上面诊断行：gpg 和 HOME 是不是你以为的那套）"
fi

echo "签名密钥：$KEY_ID"

# 公钥必须能被 keyserver 拉到，否则 Portal 校验阶段会以「找不到公钥」拒包，
# 而那条报错不会提示是哪一步漏了。所以先在本地查一次，省一个来回。
if command -v curl >/dev/null 2>&1; then
    if curl -fsS --max-time 20 \
        "https://keyserver.ubuntu.com/pks/lookup?op=get&search=0x${KEY_ID}" 2>/dev/null \
        | grep -q 'BEGIN PGP PUBLIC KEY BLOCK'; then
        echo "公钥已在 keyserver.ubuntu.com 上 ✓"
    else
        fail "keyserver.ubuntu.com 上查不到 $KEY_ID 的公钥，先上传再重跑：
    gpg --keyserver keyserver.ubuntu.com --send-keys $KEY_ID

（刚上传的话等一会儿，keyserver 之间有同步延迟）"
    fi
else
    echo "提示：本机没有 curl，跳过公钥可拉取性检查。确认已经上传过："
    echo "    gpg --keyserver keyserver.ubuntu.com --send-keys $KEY_ID"
fi
echo

read -r -s -p "GPG passphrase（密钥无密码就直接回车）: " PASS
echo

TMP="$(mktemp)"
ERR="$(mktemp)"
trap 'rm -f "$TMP" "$ERR"' EXIT
chmod 600 "$TMP"

# --batch + loopback：不弹 pinentry，passphrase 走管道，适合脚本。
if ! gpg --batch --pinentry-mode loopback --passphrase "$PASS" \
    --armor --export-secret-keys "$KEY_ID" > "$TMP" 2>"$ERR"; then
    if grep -q 'Bad passphrase' "$ERR"; then
        fail "导出私钥失败：passphrase 不对。"
    fi
    fail "导出私钥失败：$(head -3 "$ERR" | tr '\n' ' ')"
fi
[ -s "$TMP" ] || fail "导出的私钥为空，检查密钥 $KEY_ID 是否还有效"

export SIGNING_KEY="$(cat "$TMP")"
export SIGNING_PASSWORD="$PASS"

./gradlew :lambda7z:bundleForCentral

ZIP="$(ls -t build/bundle/*.zip | head -1)"
N_ART=$(unzip -l "$ZIP" | grep -cE '\.(aar|pom|jar|module)$' || true)
N_SIG=$(unzip -l "$ZIP" | grep -c '\.asc$' || true)

echo
echo "bundle   : $ZIP"
echo "构件 $N_ART 个 / 签名 $N_SIG 个"
[ "$N_SIG" -ge "$N_ART" ] || fail "签名数量少于构件，检查 SIGNING_KEY 是否生效"

echo
echo "下一步：把上面这个 zip 上传到 https://central.sonatype.com/publishing"
echo "（Publish → Upload，拖进去；校验通过后点 Publish 才会真正出现在 Maven Central）"
