"""Shared checks for official Aeri release APKs."""

import hashlib
import re
import subprocess
from pathlib import Path
from shutil import which
from zipfile import ZipFile

PACKAGE = "org.aeribrowser"
ROOT = Path(__file__).resolve().parents[1]


def read_settings(path):
    return dict(line.split("=", 1) for line in Path(path).read_text().splitlines()
                if line and not line.startswith("#"))


def verify(apk, version, settings=None, *, abi="arm64"):
    if settings is None:
        settings = read_settings(ROOT / "build/release.version")
    if settings.get("AERI_VERSION") != version:
        raise ValueError("The requested version does not match build/release.version.")
    if not re.fullmatch(r"[1-9][0-9]*", settings.get("AERI_VERSION_CODE", "")):
        raise ValueError("Invalid Android version code in build/release.version.")
    certificate = settings.get("AERI_SIGNER_SHA256", "").lower()
    if not re.fullmatch(r"[0-9a-f]{64}", certificate):
        raise ValueError("Invalid signer fingerprint in build/release.version.")
    for tool in ("aapt2", "apksigner"):
        if not which(tool):
            raise ValueError(f"Add Android SDK build-tools to PATH to use {tool}.")
    native_abi = {"arm64": "arm64-v8a", "x86_64": "x86_64"}.get(abi)
    if native_abi is None:
        raise ValueError(f"Unsupported release architecture: {abi}.")
    filename = f"Aeri-{version}-{abi}.apk"
    if apk.name != filename or not apk.is_file():
        raise ValueError(f"Expected {filename} for this release.")
    badging = subprocess.check_output(["aapt2", "dump", "badging", apk], text=True)
    package_line = next(line for line in badging.splitlines() if line.startswith("package:"))
    fields = dict(re.findall(r"(\w+)='([^']*)'", package_line))
    if fields.get("name") != PACKAGE or fields.get("versionName") != version:
        raise ValueError("The Android package ID or version differs from the release.")
    if fields.get("versionCode") != settings["AERI_VERSION_CODE"]:
        raise ValueError("The APK version code differs from build/release.version.")
    if "application-debuggable" in badging or "application-testOnly" in badging:
        raise ValueError("APK is debuggable or marked for testing.")
    with ZipFile(apk) as archive:
        abis = {name.split("/")[1] for name in archive.namelist()
                if name.startswith("lib/") and name.endswith(".so")}
        if abis != {native_abi}:
            raise ValueError(f"APK must contain only {native_abi} native libraries.")
    certs = subprocess.check_output(["apksigner", "verify", "--verbose", "--print-certs", apk], text=True)
    # SDK 37 prints the signature scheme before "Signer". Earlier versions
    # print numbered signers. A certificate can appear in more than one scheme.
    signers = re.findall(
        r"^(?:Signer #\d+|V[\d.]+ Signer(?: #\d+)?:) certificate SHA-256 digest: ([0-9a-fA-F]{64})$",
        certs, re.M,
    )
    if "Number of signers: 1" not in certs.splitlines() or {value.lower() for value in signers} != {certificate}:
        raise ValueError("APK was not signed by the Aeri release certificate.")
    with apk.open("rb") as stream:
        checksum = hashlib.file_digest(stream, "sha256").hexdigest()
    print(f"{apk.name} · Android version code {fields['versionCode']} · SHA-256 {checksum}", flush=True)

    return {"version_code": int(fields["versionCode"]), "sha256": checksum, "signer": certificate}
