import unittest

from durations import parse_duration


class ParseDurationTest(unittest.TestCase):
    def test_single_unit(self):
        self.assertEqual(parse_duration("45s"), 45)
        self.assertEqual(parse_duration("90m"), 5400)

    def test_combined_units(self):
        self.assertEqual(parse_duration("1h30m"), 5400)
        self.assertEqual(parse_duration("2d12h"), 216000)

    def test_zero(self):
        self.assertEqual(parse_duration("0s"), 0)

    def test_invalid(self):
        for text in ["", "1.5h", "-5s", "30", "1H", "1m1h", "1 h"]:
            with self.subTest(text=text):
                with self.assertRaises(ValueError):
                    parse_duration(text)


if __name__ == "__main__":
    unittest.main()
