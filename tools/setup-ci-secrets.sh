#!/usr/bin/env bash
# 一次性配置 GitHub Actions secrets（发布签名）。
# 用法：
#   bash tools/setup-ci-secrets.sh [owner/repo]
# 依赖：gh（https://cli.github.com/）且已 `gh auth login`
set -euo pipefail

REPO="${1:-33550336000/bilibilimusic}"
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
KEYSTORE="${ROOT}/yuanshen.keystore"

if ! command -v gh >/dev/null 2>&1; then
  echo "错误：未找到 gh，请先安装并执行 gh auth login" >&2
  exit 1
fi
if [ ! -f "$KEYSTORE" ]; then
  echo "错误：找不到签名文件 $KEYSTORE" >&2
  exit 1
fi

read -rsp "keystore 密码 (signing.password): " KEYSTORE_PASSWORD
echo
read -rp  "key 别名 [yuanshen]: " KEY_ALIAS
KEY_ALIAS="${KEY_ALIAS:-yuanshen}"

echo ">>> 校验 keystore 与口令/别名是否匹配"
keytool -list -keystore "$KEYSTORE" -storepass "$KEYSTORE_PASSWORD" -alias "$KEY_ALIAS" >/dev/null

echo ">>> 写入 secrets 到 $REPO"
base64 -w0 "$KEYSTORE" | gh secret set KEYSTORE_BASE64 --repo "$REPO"
printf '%s' "$KEYSTORE_PASSWORD" | gh secret set KEYSTORE_PASSWORD --repo "$REPO"
printf '%s' "$KEY_ALIAS" | gh secret set KEY_ALIAS --repo "$REPO"

echo ">>> 完成，当前 secrets："
gh secret list --repo "$REPO"
