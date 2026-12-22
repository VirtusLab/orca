import contextlib
import io
import os
import tempfile
import unittest

import bigfiles


class BigFilesTest(unittest.TestCase):
    def setUp(self):
        self.dir = tempfile.TemporaryDirectory()
        self.root = self.dir.name

    def tearDown(self):
        self.dir.cleanup()

    def write(self, path, size):
        full = os.path.join(self.root, path)
        os.makedirs(os.path.dirname(full), exist_ok=True)
        with open(full, "wb") as f:
            f.write(b"x" * size)

    def test_largest_first(self):
        self.write("a.txt", 10)
        self.write("b.txt", 30)
        self.write("c.txt", 20)
        top, count, total = bigfiles.largest(self.root, 2)
        self.assertEqual(top, [("b.txt", 30), ("c.txt", 20)])
        self.assertEqual((count, total), (3, 60))

    def test_skips_subdirectories(self):
        self.write("a.txt", 10)
        self.write("sub/b.txt", 30)
        self.assertEqual(bigfiles.largest(self.root, 10), ([("a.txt", 10)], 1, 10))

    def test_main_prints_sizes_and_total(self):
        self.write("a.txt", 10)
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            bigfiles.main([self.root])
        self.assertEqual(out.getvalue().split("\n")[0].split(), ["10", "a.txt"])
        self.assertIn("total in 1 files", out.getvalue())


if __name__ == "__main__":
    unittest.main()
