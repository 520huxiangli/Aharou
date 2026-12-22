import hashlib
import io
import os
from pathlib import Path
import sys
import unittest
import urllib.error
from unittest.mock import Mock, patch

SCRIPTS = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(SCRIPTS))
import rolling_images as rolling


class RollingImagesTest(unittest.TestCase):
    def setUp(self):
        self.name = "manjaro-lite-aarch64.tar.gz"
        self.payload = b"verified image"
        self.digest = hashlib.sha256(self.payload).hexdigest()
        self.entry = {"distro": "manjaro", "sizeBytes": len(self.payload),
                      "sha256ByAbi": {"arm64": self.digest}}
        self.sync = Mock(CNB_OWNER="owner", CNB_REPO="repo", CNB_TAG="container-images", CNB_TOKEN=True)
        self.sync.asset_name.return_value = self.name
        self.sync.sha256_file.side_effect = lambda path: hashlib.sha256(Path(path).read_bytes()).hexdigest()
        self.sync.download.side_effect = lambda url, path: Path(path).write_bytes(self.payload)
        self.sync.upload.return_value = True
        self.good = {"name": self.name, "hash_algo": "sha256", "hash_value": self.digest,
                     "size": len(self.payload), "id": 1}
        self.legacy = dict(self.good, name="slim-" + self.name, id=2)
        self.bad = dict(self.good, hash_value="0" * 64)

    def release(self, *assets):
        return {"tag_name": self.sync.CNB_TAG, "id": 7, "assets": list(assets)}

    @patch.dict(os.environ, {}, clear=True)
    @patch.object(rolling.time, "sleep")
    @patch.object(rolling.urllib.request, "urlopen")
    def test_limit_honors_retry_after(self, request, sleep):
        request.side_effect = [urllib.error.HTTPError(rolling.MANJARO_ARM_API, 403, "rate limit exceeded",
                                                     {"Retry-After": "9"}, io.BytesIO()),
                               io.BytesIO(b'{"tag_name":"20261102"}')]
        self.assertEqual(rolling.manjaro_release("offline")["tag_name"], "20261102")
        sleep.assert_called_once_with(9)

    @patch.dict(os.environ, {}, clear=True)
    @patch.object(rolling.time, "sleep")
    @patch.object(rolling.urllib.request, "urlopen")
    def test_forbidden_is_not_retried_as_rate_limit(self, request, sleep):
        request.side_effect = urllib.error.HTTPError(rolling.MANJARO_ARM_API, 403, "denied", {}, io.BytesIO())
        with self.assertRaisesRegex(RuntimeError, "403"):
            rolling.manjaro_release("offline")
        sleep.assert_not_called()

    def test_matching_name_skips_transfer(self):
        self.sync.get_release.return_value = self.release(self.good)
        rolling.repair_manjaro(self.sync, self.entry)
        self.sync.download.assert_not_called()
        self.sync.upload.assert_not_called()

    @patch.object(rolling, "verify_remote")
    def test_repair_uses_verified_bytes_and_canonical_name(self, verify):
        self.sync.get_release.side_effect = [self.release(self.bad, self.legacy),
                                             self.release(dict(self.bad, url="rotated"), self.legacy)]
        rolling.repair_manjaro(self.sync, self.entry)
        self.assertTrue(self.sync.download.call_args.args[0].endswith("/slim-" + self.name))
        self.assertEqual(Path(self.sync.upload.call_args.args[1]).name, self.name)
        verify.assert_called_once_with(self.sync, rolling._url(self.sync, self.name), self.digest, len(self.payload))

    def test_wrong_legacy_metadata_or_content_never_overwrites(self):
        self.sync.get_release.return_value = self.release(self.bad, dict(self.legacy, size=1))
        with self.assertRaisesRegex(rolling.PublishError, "LegacyAssetMissingOrMismatch"):
            rolling.repair_manjaro(self.sync, self.entry)
        self.sync.download.assert_not_called()
        self.sync.get_release.return_value = self.release(self.bad, self.legacy)
        self.payload = b"X" * len(self.payload)
        with self.assertRaisesRegex(rolling.PublishError, "LegacyBytesMismatch"):
            rolling.repair_manjaro(self.sync, self.entry)
        self.sync.upload.assert_not_called()

    def test_changed_destination_aborts_repair(self):
        self.sync.get_release.side_effect = [self.release(self.bad, self.legacy), self.release(dict(self.bad, id=99))]
        with self.assertRaisesRegex(rolling.PublishError, "DestinationChanged"):
            rolling.repair_manjaro(self.sync, self.entry)
        self.sync.upload.assert_not_called()

    @patch.object(rolling.time, "sleep")
    @patch.object(rolling, "verify_remote", side_effect=rolling.PublishError("mismatch"))
    def test_failed_remote_verification_does_not_publish_metadata(self, verify, sleep):
        self.sync.slim_rootfs.side_effect = lambda src, dest, distro: Path(dest).write_bytes(self.payload)
        info = {"urls": {"arm64": "offline"}}
        rolling_error = rolling.PublishError
        with self.assertRaisesRegex(rolling_error, "RollingDownloadVerificationFailed"):
            rolling.publish_rolling(self.sync, self.release(self.bad), self.entry, info)
        self.sync.upload.assert_called_once()
        self.assertEqual(Path(self.sync.upload.call_args.args[1]).name, self.name)
        self.assertEqual(verify.call_count, 3)
        self.assertNotIn("hashes", info)
        self.assertNotIn("slimSizes", info)
