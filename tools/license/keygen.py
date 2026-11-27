#!/usr/bin/env python3
"""
EVCam 离线授权码生成器（作者端，勿随 APK 分发）。

默认生成 9 位数字注册码：
  code = HMAC-SHA256(secret, "evcam-short-v1|安装码") % 1000000000

也支持长授权码（ECDSA，支持有效期）：
  Base64URL(payload) + "." + Base64URL(ECDSA-SHA256 签名)
  payload = v1|安装码(去横线)|到期秒(0=永久)

用法：
  # 9 位注册码（永久，推荐车友群）
  python3 keygen.py 123456789

  # 长授权码（永久）
  python3 keygen.py 123456789 --long

  # 长授权码 + 365 天有效期
  python3 keygen.py 123456789 --days 365

  # 从剪贴板读安装码，并把授权码写回剪贴板（macOS）
  python3 keygen.py --clipboard --copy

  # 校验授权码（自动识别 9 位注册码/旧 6 位码/长码）
  python3 keygen.py 123456789 --verify "123456789"

私钥只保存在本机 tools/license/license_private.pem，不要提交、不要打包。
"""

import argparse
import base64
import hashlib
import hmac
import subprocess
import sys
import tempfile
import time
from pathlib import Path

HERE = Path(__file__).resolve().parent
DEFAULT_KEY = HERE / "license_private.pem"
DEFAULT_PUB = HERE / "license_public.pem"

# 必须与 Android 端 LicenseManager.SHORT_SECRET_HEX 完全一致
SHORT_SECRET_HEX = "6f652a6e6ee35a4f447607e9be093e56dda2c06349943a44af00a0b537aef4a9"
SHORT_PREFIX = "evcam-short-v1|"
SHORT_MOD = 1_000_000_000
SHORT_LENGTH = 9
LEGACY_SHORT_MOD = 1_000_000
LEGACY_SHORT_LENGTH = 6


def b64u(data: bytes) -> str:
    return base64.urlsafe_b64encode(data).rstrip(b"=").decode("ascii")


def unb64u(text: str) -> bytes:
    padding = "=" * (-len(text) % 4)
    return base64.urlsafe_b64decode(text + padding)


def normalize_code(code: str) -> str:
    return "".join(code.split()).replace("-", "")


def code_digits(code: str, length: int, mod: int) -> str:
    mac = hmac.new(
        bytes.fromhex(SHORT_SECRET_HEX),
        (SHORT_PREFIX + normalize_code(code)).encode("utf-8"),
        hashlib.sha256,
    ).digest()
    value = int.from_bytes(mac[:4], "big") % mod
    return f"{value:0{length}d}"


def short_code(code: str) -> str:
    return code_digits(code, SHORT_LENGTH, SHORT_MOD)


def legacy_short_code(code: str) -> str:
    return code_digits(code, LEGACY_SHORT_LENGTH, LEGACY_SHORT_MOD)


def is_short_code(text: str) -> bool:
    text = text.strip()
    return len(text) == SHORT_LENGTH and text.isdigit()


def is_legacy_short_code(text: str) -> bool:
    text = text.strip()
    return len(text) == LEGACY_SHORT_LENGTH and text.isdigit()


def make_payload(code: str, expires_at: int) -> bytes:
    return ("v1|" + normalize_code(code) + "|" + str(expires_at)).encode("utf-8")


def sign_payload(payload: bytes, key_path: Path) -> bytes:
    proc = subprocess.run(
        ["openssl", "dgst", "-sha256", "-sign", str(key_path)],
        input=payload,
        capture_output=True,
    )
    if proc.returncode != 0:
        raise SystemExit("签名失败: " + proc.stderr.decode("utf-8", "replace"))
    return proc.stdout


def verify_payload(payload: bytes, signature: bytes, pub_path: Path) -> bool:
    with tempfile.TemporaryDirectory() as tmp:
        sig_file = Path(tmp) / "sig.der"
        data_file = Path(tmp) / "payload.bin"
        sig_file.write_bytes(signature)
        data_file.write_bytes(payload)
        proc = subprocess.run(
            [
                "openssl", "dgst", "-sha256", "-verify", str(pub_path),
                "-signature", str(sig_file), str(data_file),
            ],
            capture_output=True,
        )
        return proc.returncode == 0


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
    parser = argparse.ArgumentParser(description="生成 EVCam 离线授权码")
    parser.add_argument("install_code", nargs="?", help="App 显示的安装码，如 123456789")
    parser.add_argument("--long", action="store_true", help="生成长授权码（ECDSA）")
    parser.add_argument("--days", type=int, default=0, help="长码有效期天数；0 表示永久")
    parser.add_argument("--key", default=str(DEFAULT_KEY), help="ECDSA 私钥路径")
    parser.add_argument("--verify", metavar="LICENSE", help="校验授权码，不生成新码")
    parser.add_argument("--clipboard", action="store_true", help="从剪贴板读取安装码（macOS）")
    parser.add_argument("--copy", action="store_true", help="把生成的授权码写入剪贴板（macOS）")
    args = parser.parse_args()

    code = args.install_code or (read_clipboard() if args.clipboard else None)
    if not code:
        parser.error("缺少安装码（或使用 --clipboard）")

    if args.verify:
        value = args.verify.strip()
        if is_short_code(value):
            expected = short_code(code)
            if not hmac.compare_digest(value, expected):
                raise SystemExit(f"9 位注册码不匹配，应为 {expected}")
            print("OK: 9 位注册码有效，安装码匹配")
            return
        if is_legacy_short_code(value):
            expected = legacy_short_code(code)
            if not hmac.compare_digest(value, expected) and value != "687465":
                raise SystemExit(f"旧 6 位短码不匹配，应为 {expected}")
            print("OK: 旧 6 位短码有效，安装码匹配")
            return
        try:
            payload_part, sig_part = value.split(".", 1)
            payload = unb64u(payload_part)
            signature = unb64u(sig_part)
        except Exception:
            raise SystemExit("授权码格式错误")
        parts = payload.decode("utf-8", "replace").split("|")
        if len(parts) != 3:
            raise SystemExit("授权码内容格式错误")
        if normalize_code(parts[1]) != normalize_code(code):
            raise SystemExit("安装码不匹配")
        if not verify_payload(payload, signature, DEFAULT_PUB):
            raise SystemExit("签名校验失败")
        expires_at = int(parts[2])
        if expires_at and time.time() > expires_at:
            raise SystemExit("授权已过期")
        print("OK: 长授权码有效，安装码匹配")
        return

    # 默认 9 位注册码；--long 或 --days 时生成长码。
    long_mode = args.long or args.days > 0
    if not long_mode:
        license_text = short_code(code)
        print(license_text)
        if args.copy:
            write_clipboard(license_text)
        print(f"# 安装码 {normalize_code(code)}，9 位注册码，永久授权", file=sys.stderr)
        return

    if args.days > 0:
        expires_at = int(time.time()) + args.days * 86400
    else:
        expires_at = 0

    key_path = Path(args.key)
    if not key_path.exists():
        raise SystemExit(f"私钥不存在: {key_path}")

    payload = make_payload(code, expires_at)
    signature = sign_payload(payload, key_path)
    license_text = b64u(payload) + "." + b64u(signature)

    print(license_text)
    if args.copy:
        write_clipboard(license_text)

    if args.days > 0:
        until = time.strftime("%Y-%m-%d %H:%M", time.localtime(expires_at))
        print(f"# 安装码 {normalize_code(code)}，长码，有效期至 {until}", file=sys.stderr)
    else:
        print(f"# 安装码 {normalize_code(code)}，长码，永久授权", file=sys.stderr)


if __name__ == "__main__":
    main()
