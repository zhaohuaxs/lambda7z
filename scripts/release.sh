#!/usr/bin/env bash
# 出一份可直接上传 central.sonatype.com 的 bundle（含 .asc 签名）。
#
# 前置：
#   1. 本机已有 GPG 密钥，且公钥已上传到 keyserver
#   2. ANDROID_HOME 已设
#
# 用法：bash scripts/release.sh
set -euo pipefail
cd "$(dirname "$0")/.."

fail() { echo "错误：$*" >&2; exit 1; }

[ -n "${ANDROID_HOME:-}${ANDROID_SDK_ROOT:-}" ] || fail "先设 ANDROID_HOME"

KEY_ID="$(gpg --list-secret-keys --with-colons 2>/dev/null | awk -F: '/^sec:/{print $5; exit}')"
[ -n "$KEY_ID" ] || fail "本机没有 GPG 密钥。先生成：
    gpg --full-generate-key          # RSA and RSA，4096，有效期 2y
    gpg --keyserver keyserver.ubuntu.com --send-keys <KEY_ID>

公钥必须上传，否则 Portal 校验时拉不到，签名会一致失败。"

echo "签名密钥：$KEY_ID"
echo "确认公钥已在 keyserver 上："
echo "    gpg --keyserver keyserver.ubuntu.com --send-keys $KEY_ID"
echo

read -r -s -p "GPG passphrase（密钥无密码就直接回车）: " PASS
echo

TMP="$(mktemp)"
trap 'rm -f "$TMP"' EXIT
chmod 600 "$TMP"

# --batch + loopback：不弹 pinentry，passphrase 走管道，适合脚本。
gpg --batch --pinentry-mode loopback --passphrase "$PASS" \
    --armor --export-secret-keys "$KEY_ID" > "$TMP" 2>/dev/null \
    || fail "导出私钥失败（passphrase 不对？）"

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
