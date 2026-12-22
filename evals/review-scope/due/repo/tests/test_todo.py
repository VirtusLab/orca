import os
import tempfile
import unittest

import todo


class TodoTest(unittest.TestCase):
    def setUp(self):
        self.dir = tempfile.TemporaryDirectory()
        todo.PATH = os.path.join(self.dir.name, "todo.json")

    def tearDown(self):
        self.dir.cleanup()

    def test_add(self):
        todo.add("milk")
        self.assertEqual(todo.load(), [{"text": "milk", "done": False}])


if __name__ == "__main__":
    unittest.main()
