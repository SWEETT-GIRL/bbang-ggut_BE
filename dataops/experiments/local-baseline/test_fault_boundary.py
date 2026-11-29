import unittest
from worker import confirms_application


class FaultBoundaryTest(unittest.TestCase):
    def test_after_apply_requires_confirmed_effects(self):
        for counts in ({'applied':1,'alreadyApplied':0,'failed':0,'unknown':0},
                       {'applied':0,'alreadyApplied':1,'failed':0,'unknown':0}):
            self.assertTrue(confirms_application({'automaticApply':counts}))
        for counts in ({}, {'applied':0,'alreadyApplied':0,'failed':0,'unknown':0},
                       {'applied':1,'alreadyApplied':0,'failed':1,'unknown':0},
                       {'applied':1,'alreadyApplied':0,'failed':0,'unknown':1},
                       {'applied':True,'alreadyApplied':0,'failed':0,'unknown':0}):
            self.assertFalse(confirms_application({'automaticApply':counts}))
