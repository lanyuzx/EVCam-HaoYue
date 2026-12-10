#!/system/bin/sh
# 为 Magisk 模块预置所有候选 AVM 进程名的 wrapper 路径。
#
# 背景：Magisk 只能覆盖模块包里【已存在】的路径，运行时无法在 /vendor/bin
# 生成新文件。因此必须把每个候选进程名的 wrapper 预先打进模块，开机时由
# service.sh 选择真正在跑的那一个（见 service.sh 的 detect_avm）。
#
# 每个候选生成两个文件：
#   system/vendor/bin/<name>        —— wrapper 脚本（内容相同，按 $0 反推名字）
#   system/vendor/bin/<name>.real   —— 占位（真实原厂二进制由 service.sh 备份）
#
# 用法：sh tools/gen_avm_wrappers.sh

set -e
cd "$(dirname "$0")/.."

BIN=magisk/evcam_avm_hook/system/vendor/bin
WRAPPER_SRC=$BIN/ecarx_avm

CANDIDATES="ecarx_avm ecarx_avm_service ecarx_avm_svc ecarx_avm_daemon \
ecarx_avm_server ecarx_surround ecarx_surround_view ecarx_surround_service \
ecarx_panorama ecarx_panorama_view ecarx_adas_avm avm_service avm_server \
amvview ecarx_360 ecarx_360view"

[ -f "$WRAPPER_SRC" ] || { echo "missing $WRAPPER_SRC"; exit 1; }

# 先清掉上一轮生成的（保留基准 wrapper 自己）
for f in "$BIN"/*; do
    base=$(basename "$f")
    case "$base" in
        ecarx_avm|ecarx_avm.real) continue ;;
    esac
    rm -f "$f"
done

count=0
for name in $CANDIDATES; do
    case "$name" in
        ecarx_avm) continue ;;   # 基准 wrapper 已存在
    esac
    cp "$WRAPPER_SRC" "$BIN/$name"
    chmod 755 "$BIN/$name"
    count=$((count+1))
done

echo "generated $count wrapper paths under $BIN"
ls "$BIN" | head -40
