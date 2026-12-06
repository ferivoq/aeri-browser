import contextlib
import hashlib
import importlib.machinery
import importlib.util
import io
import json
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import patch
from zipfile import ZipFile

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "tools"))
import aeri_release

loader = importlib.machinery.SourceFileLoader("update_fdroid", str(ROOT / "tools/update-fdroid"))
spec = importlib.util.spec_from_loader(loader.name, loader)
publication = importlib.util.module_from_spec(spec)
loader.exec_module(publication)

SIGNER = "ab" * 32
SETTINGS = {"AERI_VERSION": "1.2.3", "AERI_VERSION_CODE": "123", "AERI_SIGNER_SHA256": SIGNER}
BADGING = "package: name='org.aeribrowser' versionCode='123' versionName='1.2.3'\n"
CERTS = f"Number of signers: 1\nSigner #1 certificate SHA-256 digest: {SIGNER}\n"


def manifest():
    return {"version": "1.2.3", "tag": "v1.2.3", "prerelease": False,
            "filename": "Aeri-1.2.3-arm64.apk", "sha256": "ab" * 32, "size_bytes": 100,
            "download_url": "https://github.com/ferivoq/aeri-browser/releases/download/v1.2.3/Aeri-1.2.3-arm64.apk"}


class PublicationTests(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.root = Path(self.temporary.name)
        self.apk = self.root / "Aeri-1.2.3-arm64.apk"
        with ZipFile(self.apk, "w") as archive:
            archive.writestr("lib/arm64-v8a/libchrome.so", b"fixture")

    def read_manifest(self, data):
        path = self.root / "release.json"
        path.write_text(json.dumps(data))
        return publication.read_release(path)

    def verify_apk(self, badging=BADGING, certs=CERTS):
        with patch.object(aeri_release, "which", return_value="/sdk/tool"), \
             patch.object(aeri_release.subprocess, "check_output", side_effect=[badging, certs]), \
             contextlib.redirect_stdout(io.StringIO()):
            return aeri_release.verify(self.apk, "1.2.3", SETTINGS)

    def test_release_accepts_only_the_official_stable_asset(self):
        self.assertEqual(self.read_manifest(manifest())["tag"], "v1.2.3")
        for field, value in [("prerelease", True), ("version", "1.2.3-beta"), ("tag", "main"),
                             ("filename", "other.apk"), ("sha256", "invalid"), ("size_bytes", True),
                             ("size_bytes", publication.SIZE_LIMIT),
                             ("download_url", "https://example.com/Aeri-1.2.3-arm64.apk")]:
            with self.subTest(field=field, value=value), self.assertRaises(ValueError):
                self.read_manifest({**manifest(), field: value})

    def test_download_size_and_hash_are_both_checked(self):
        good = {**manifest(), "size_bytes": self.apk.stat().st_size,
                "sha256": hashlib.sha256(self.apk.read_bytes()).hexdigest()}
        publication.check_download(self.apk, good)
        for changes in ({"size_bytes": good["size_bytes"] + 1}, {"sha256": "00" * 32}):
            with self.subTest(changes=changes), self.assertRaises(ValueError):
                publication.check_download(self.apk, {**good, **changes})

    def test_package_version_and_public_signature_are_verified(self):
        self.assertEqual(self.verify_apk()["version_code"], 123)
        self.assertEqual(self.verify_apk()["signer"], SIGNER)
        for badging in [BADGING.replace("org.aeribrowser", "org.aeribrowser.dev"),
                        BADGING.replace("'123'", "'124'"), BADGING.replace("'1.2.3'", "'1.2.4'"),
                        BADGING + "application-debuggable\n", BADGING + "application-testOnly\n"]:
            with self.subTest(badging=badging), self.assertRaises(ValueError):
                self.verify_apk(badging=badging)
        for certs in [CERTS.replace(SIGNER, "cd" * 32), CERTS.replace("signers: 1", "signers: 2")]:
            with self.subTest(certs=certs), self.assertRaises(ValueError):
                self.verify_apk(certs=certs)

    def test_new_android_signer_output_is_supported(self):
        self.assertEqual(self.verify_apk(certs=CERTS.replace("Signer #1", "V3 Signer:"))["signer"], SIGNER)

    def test_non_arm64_apk_is_rejected(self):
        with ZipFile(self.apk, "a") as archive:
            archive.writestr("lib/x86_64/libchrome.so", b"fixture")
        with self.assertRaises(ValueError):
            self.verify_apk()

    def test_release_version_settings_must_match(self):
        with self.assertRaises(ValueError):
            aeri_release.verify(self.apk, "1.2.4", SETTINGS)

    def test_existing_repository_cannot_be_downgraded(self):
        previous = {"packages": {aeri_release.PACKAGE: {"versions": {
            "hash": {"manifest": {"versionCode": 123}},
        }}}}
        publication.check_rollback(123, previous)
        publication.check_rollback(124, previous)
        publication.check_rollback(1, {})
        with self.assertRaises(ValueError):
            publication.check_rollback(122, previous)

    def test_signed_entry_hash_protects_the_index(self):
        identity = {"fingerprint": SIGNER, "url": "https://aeri.example/fdroid/repo"}
        release = manifest()
        repo = self.root / "repo"
        repo.mkdir()
        data = {"repo": {"address": identity["url"]}, "packages": {aeri_release.PACKAGE: {"versions": {
            release["sha256"]: {"manifest": {"versionCode": 123}, "file": {"size": 100}},
        }}}}
        raw = json.dumps(data).encode()
        (repo / "index-v2.json").write_bytes(raw)
        signed = ({"index": {"sha256": hashlib.sha256(raw).hexdigest()}}, b"cert", SIGNER)
        with patch.object(publication.index, "get_index_from_jar", return_value=signed):
            self.assertEqual(publication.verify_index(repo, identity, release, 123), SIGNER)
            (repo / "index-v2.json").write_bytes(raw + b" ")
            with self.assertRaises(ValueError):
                publication.verify_index(repo, identity, release, 123)


if __name__ == "__main__":
    unittest.main()
