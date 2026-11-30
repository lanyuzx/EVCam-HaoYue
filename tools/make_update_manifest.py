#!/usr/bin/env python3
"""Generate the two assets to upload to a stable GitHub Release."""
import argparse
import base64
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess

TRACK = "haoyue-l-2023"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("apk", type=Path)
    parser.add_argument("--flavor", required=True, choices=("platform", "standard"))
    parser.add_argument("--tag", required=True)
    parser.add_argument("--notes", type=Path)
    parser.add_argument("--out", required=True, type=Path)
    parser.add_argument("--apkanalyzer", default="apkanalyzer")
    args = parser.parse_args()
    if not re.fullmatch(r"v[0-9][0-9A-Za-z._-]{0,63}", args.tag):
        parser.error("invalid release tag")

    manifest = subprocess.check_output([args.apkanalyzer, "manifest", "print", args.apk])
    import xml.etree.ElementTree as ET

    root = ET.fromstring(manifest)
    android = "{http://schemas.android.com/apk/res/android}"
    track = root.find(f"application/meta-data[@{android}name='com.kooo.evcam.UPDATE_TRACK']")
    if track is None or track.get(android + "value") != TRACK:
        parser.error("APK is not a Haoyue L 2023 build")
    shared_uid = root.get(android + "sharedUserId")
    if shared_uid != ("android.uid.shell" if args.flavor == "platform" else None):
        parser.error("APK shared UID does not match the selected flavor")
    package_name = root.get("package")
    version_code = int(root.get(android + "versionCode", "0"))
    version_name = root.get(android + "versionName", "")
    if (package_name != "com.kooo.evcam" or version_code <= 0
            or not re.fullmatch(r"[0-9][0-9A-Za-z._-]{0,63}", version_name)):
        parser.error("unexpected package or version")
    size = args.apk.stat().st_size
    notes = args.notes.read_text(encoding="utf-8") if args.notes else ""
    if not 0 < size <= 256 * 1024 * 1024 or len(notes.encode("utf-16-le")) > 8000:
        parser.error("APK or notes exceed the update client limit")

    digest = hashlib.sha256()
    with args.apk.open("rb") as apk:
        for chunk in iter(lambda: apk.read(1024 * 1024), b""):
            digest.update(chunk)
    payload = json.dumps({
        "track": TRACK, "flavor": args.flavor, "packageName": package_name, "versionCode": version_code,
        "versionName": version_name, "size": size, "sha256": digest.hexdigest(),
        "tag": args.tag, "notes": notes,
    }, ensure_ascii=False, separators=(",", ":")).encode("utf-8")

    private_dir = Path(os.environ.get("EVCAM_PRIVATE_DIR", Path.home() / ".evcam-private"))
    command = ["openssl", "dgst", "-sha256", "-sign", str(private_dir / "update-signing.pem")]
    env = dict(os.environ)
    if "EVCAM_KEY_PASS" not in env:
        env["EVCAM_KEY_PASS"] = subprocess.check_output([
            "security", "find-generic-password", "-s", "EVCam Update Signing",
            "-a", env["USER"], "-w",
        ], text=True).rstrip("\n")
    signature = subprocess.check_output(command + ["-passin", "env:EVCAM_KEY_PASS"], input=payload, env=env)
    args.out.mkdir(parents=True, exist_ok=True)
    shutil.copyfile(args.apk, args.out / f"EVCam-{TRACK}-{args.flavor}.apk")
    (args.out / f"update-{TRACK}-{args.flavor}.json").write_text(json.dumps({
        "payload": base64.b64encode(payload).decode("ascii"),
        "signature": base64.b64encode(signature).decode("ascii"),
    }), encoding="utf-8")


if __name__ == "__main__":
    main()
