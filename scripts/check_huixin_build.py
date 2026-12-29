"""Packaging checks with synthetic data. No campus network access."""
import tempfile
import unittest
import zipfile
from pathlib import Path
from build_huixin_test import SECRET, validate_key, check_archive, DESCRIPTOR, RETIRED_ASSET, AUTH_ASSET
from sign_huixin_test import _direct_entries


class Packaging(unittest.TestCase):
    def test_key_input(self):
        for key in ("test-owned-key", 'test"quote\\slash', "0123456789abcdef" * 2):
            self.assertEqual(validate_key({SECRET: key}), key)
        for key in ("", " ", "test\nvalue", " test-key", "test-key ", "x" * 1025, "test\x7fkey"):
            with self.assertRaises(ValueError) as failure:
                validate_key({SECRET: key})
            if len(key) > 2:
                self.assertNotIn(key, str(failure.exception))

    def test_native_archive(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "app.apk"
            for extra in (None, DESCRIPTOR, RETIRED_ASSET, "assets/" + AUTH_ASSET, "assets/huixin-test-grant.json"):
                with zipfile.ZipFile(path, "w") as archive:
                    archive.writestr("classes.dex", b"synthetic")
                    if extra:
                        archive.writestr(extra, b"stale")
                if extra:
                    with self.assertRaises(ValueError):
                        check_archive(path)
                else:
                    check_archive(path)
                    self.assertIn("classes.dex", _direct_entries(path))


if __name__ == "__main__":
    unittest.main()
