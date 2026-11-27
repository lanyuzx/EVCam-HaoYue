#!/bin/bash
# EVCam 授权码生成器（双击运行）
# 用法：
#   1. 车主把安装码发给你，复制到剪贴板
#   2. 双击本文件
#   3. 直接回车 = 永久授权；输入 365 = 一年
#   4. 生成的授权码会自动复制到剪贴板，直接粘贴给车主

set -u
cd "$(dirname "$0")" || exit 1

echo "======================================"
echo "        EVCam 授权码生成器"
echo "======================================"
echo

CODE="${1:-}"
if [ -z "$CODE" ]; then
    CODE="$(pbpaste 2>/dev/null | tr -d '[:space:]')"
fi

if [ -z "$CODE" ]; then
    read -r -p "请粘贴车主发来的安装码，然后回车: " CODE
fi

CODE="$(printf '%s' "$CODE" | tr -d '[:space:]')"
if [ -z "$CODE" ]; then
    echo "没有安装码，退出。"
    read -r -p "按回车关闭..."
    exit 1
fi

DAYS="${2:-}"
if [ -z "$DAYS" ]; then
    read -r -p "有效期天数（直接回车 = 永久 9 位注册码；输入天数 = 长码）: " DAYS
fi
if [ -z "$DAYS" ]; then
    DAYS=0
fi

echo
echo "安装码: $CODE"
if [ "$DAYS" = "0" ]; then
    echo "有效期: 永久"
else
    echo "有效期: $DAYS 天"
fi
echo

ERR_FILE="$(mktemp)"
LICENSE_TEXT="$(python3 keygen.py "$CODE" --days "$DAYS" 2>"$ERR_FILE")"
STATUS=$?
cat "$ERR_FILE" >&2
rm -f "$ERR_FILE"

if [ "$STATUS" -ne 0 ] || [ -z "$LICENSE_TEXT" ]; then
    echo
    echo "生成失败，请把上面的错误发给开发者。"
    read -r -p "按回车关闭..."
    exit 1
fi

printf '%s' "$LICENSE_TEXT" | pbcopy

echo "--------------------------------------"
echo "授权码（已复制到剪贴板）："
echo
echo "$LICENSE_TEXT"
echo
echo "--------------------------------------"
echo "直接把授权码粘贴给车主即可。"
echo
read -r -p "按回车关闭..."
