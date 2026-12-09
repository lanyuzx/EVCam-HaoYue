#!/usr/bin/env python3
"""
EVCam 离线授权码生成器（作者端，勿随 APK 分发）。

只生成 9 位数字注册码：
  code = HMAC-SHA256(secret, "evcam-short-v1|安装码") % 1000000000

（2026-11-28 决策：固定万能码、旧 6 位码、ECDSA 长授权码全部移除，
授权一律采用按安装码生成的 9 位注册码。）

用法：
  python3 keygen.py <安装码>            # 生成 9 位注册码
  python3 keygen.py <安装码> --verify <注册码>   # 校验注册码
  python3 keygen.py --clipboard --copy  # 从剪贴板读安装码，生成码写回剪贴板
"""

import argparse
import hashlib
import hmac
import os
import subprocess
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent

def load_secret() -> bytes:
    private_dir = Path(os.environ.get("EVCAM_PRIVATE_DIR", Path.home() / ".evcam-private"))
    try:
        for line in (private_dir / "build.properties").read_text().splitlines():
            name, _, value = line.partition("=")
            if name.strip() == "license.secret":
                secret = bytes.fromhex(value.strip())
                if len(secret) == 32:
                    return secret
    except (OSError, ValueError):
        pass
    raise SystemExit("缺少有效的本地授权密钥配置")

SHORT_PREFIX = "evcam-short-v1|"
SHORT_LENGTH = 9
SHORT_MOD = 1_000_000_000


def normalize_code(code: str) -> str:
    return "".join(code.split()).replace("-", "")


def short_code(code: str) -> str:
    mac = hmac.new(
        load_secret(),
        (SHORT_PREFIX + normalize_code(code)).encode("utf-8"),
        hashlib.sha256,
    ).digest()
    value = int.from_bytes(mac[:4], "big") % SHORT_MOD
    return f"{value:0{SHORT_LENGTH}d}"


def is_short_code(text: str) -> bool:
    text = text.strip()
    return len(text) == SHORT_LENGTH and text.isdigit()


def read_clipboard() -> str:
    try:
        return subprocess.run(["pbpaste"], capture_output=True, text=True, check=True).stdout
    except Exception:
        raise SystemExit("当前系统不支持读取剪贴板，请直接传入安装码")


def write_clipboard(text: str) -> None:
    try:
        subprocess.run(["pbcopy"], input=text, text=True, check=True)
    except Exception:
        pass


def main() -> None:
    parser = argparse.ArgumentParser(description="生成 EVCam 9 位注册码")
    parser.add_argument("install_code", nargs="?", help="App 显示的安装码，如 123456789")
    parser.add_argument("--verify", metavar="CODE", help="校验注册码，不生成新码")
    parser.add_argument("--clipboard", action="store_true", help="从剪贴板读取安装码（macOS）")
    parser.add_argument("--copy", action="store_true", help="把生成的注册码写入剪贴板（macOS）")
    args = parser.parse_args()

    code = args.install_code or (read_clipboard() if args.clipboard else None)
    if not code:
        parser.error("缺少安装码（或使用 --clipboard）")

    if args.verify:
        value = args.verify.strip()
        if not is_short_code(value):
            raise SystemExit("注册码必须是 9 位数字")
        expected = short_code(code)
        if not hmac.compare_digest(value, expected):
            raise SystemExit(f"9 位注册码不匹配，应为 {expected}")
        print("OK: 9 位注册码有效，安装码匹配")
        return

    license_text = short_code(code)
    print(license_text)
    if args.copy:
        write_clipboard(license_text)
    print(f"# 安装码 {normalize_code(code)}，9 位注册码，永久授权", file=sys.stderr)


if __name__ == "__main__":
    main()
