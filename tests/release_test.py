"""Exercise the GitHub build's version policy without touching the working tree."""
from pathlib import Path
import sys
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from release import next_version


class Versions(unittest.TestCase):
    def test_first_automated_release(self):
        self.assertEqual(next_version('4', '1.3', '4 1.3 tag', 1), ('5', '1.3.1'))

    def test_gaps_and_restarted_counter(self):
        self.assertEqual(next_version('4', '1.3', '6 1.3.2 release', 5), ('9', '1.3.5'))
        self.assertEqual(next_version('4', '1.3', '9 1.3.5 release', 1), ('10', '1.3.6'))

    def test_manual_minor_bump(self):
        self.assertEqual(next_version('8', '1.4', '27 1.3.23 release', 2), ('28', '1.4.2'))

    def test_no_rollback_or_invalid_tag(self):
        for prior, number in [('4 1.4 tag', 1), ('4 1.3 tag', -1),
                              ('4 1.3 tag', 1000000), ('4 1.3.999999 release', 1)]:
            with self.assertRaises(SystemExit):
                next_version('4', '1.3', prior, number)


if __name__ == '__main__':
    unittest.main()
