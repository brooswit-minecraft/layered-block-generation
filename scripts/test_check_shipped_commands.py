import re
import unittest

from check_shipped_commands import COHORT, Cohort, wait_until


class TestHeldCohort(unittest.TestCase):
    def test_direct_count_rejects_early_or_invalid_events(self):
        valid = Cohort.from_match(re.search(COHORT, "QA cohort held=20 early=0 landed=11 released=true"))
        self.assertEqual(valid, Cohort(20, 0, 11, True))
        for text in ("QA cohort held=20 early=1 landed=11 released=true",
                     "QA cohort held=20 early=0 landed=21 released=true",
                     "QA cohort held=20 early=0 landed=1 released=false"):
            with self.assertRaises(RuntimeError):
                Cohort.from_match(re.search(COHORT, text))

    def test_release_count_cannot_change_or_count_before_release(self):
        class Server:
            def run(self, _command, _pattern):
                return re.search(COHORT, "QA cohort held=21 early=0 landed=12 released=true")
        with self.assertRaises(RuntimeError):
            wait_until(Server(), "changed", True, lambda c: c.landed > c.held // 2, frozen_held=20)
        with self.assertRaises(RuntimeError):
            wait_until(Server(), "not released", False, lambda c: c.held >= 20)
