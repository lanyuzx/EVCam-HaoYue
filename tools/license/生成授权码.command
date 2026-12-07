#!/bin/bash
# EVCam 授权码生成器（双击运行）
# 用法：
#   1. 车主把安装码发给你，复制到剪贴板
#   2. 双击本文件
#   3. 生成的 9 位注册码会自动复制到剪贴板，直接粘贴给车主

# 2026-11-28 决策：固定通用码（作者/售后）、旧 6 位码以及
# ECDSA 长授权码均已全部移除，授权只保留 9 位注册码。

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

echo
echo "安装码: $CODE"
echo

ERR_FILE="$(mktemp)"
LICENSE_TEXT="$(python3 keygen.py "$CODE" 2>"$ERR_FILE")"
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
echo "9 位注册码（已复制到剪贴板）："
echo
echo "$LICENSE_TEXT"
echo
echo "--------------------------------------"
echo "直接把注册码粘贴给车主即可。"
echo
read -r -p "按回车关闭..."
