import unittest

from check_shipped_commands import held_ready_transitions, landed_transitions


class TestHeldCohort(unittest.TestCase):
    def test_only_same_genuinely_ready_held_write_can_prove_release(self):
        ready = ("Deferred floor transition at 4001 -22 4000: neighbouring chunk not ready "
                 "(this chunk 250,250 generation FULL yes, ticket FULL yes; "
                 "needs 249,250 generation FULL yes, ticket FULL yes, held by the QA fixture)")
        unavailable = ready.replace("4001", "4002").replace("ticket FULL yes, held", "ticket FULL no, held")
        outside = ready.replace("4001", "4159")
        no_hold = ready.replace(", held by the QA fixture", "")
        cohort = held_ready_transitions("\n".join((ready, unavailable, outside, no_hold)))
        self.assertEqual(cohort, {("floor", "4001", "-22", "4000")})
        actual = "Applied deferred floor write (transition at 4001 -22 4000) to 4001, -21, 4000: air -> layered"
        other = actual.replace("4001", "4002")
        failed = actual.replace("Applied deferred", "Deferred").replace("air -> layered", "did not take")
        self.assertEqual(cohort & landed_transitions(other + "\n" + failed), set())
        self.assertEqual(cohort & landed_transitions(other + "\n" + actual), cohort)
