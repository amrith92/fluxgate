import unittest
from validate_instructive_listing import has_sampled_instruction


class ListingValidationTest(unittest.TestCase):
    HEADER = '  offset  bytes       instruction   count       %\n'

    def test_sampled_instruction(self):
        self.assertTrue(has_sampled_instruction(self.HEADER + '  +0x1d  f0 48 0f b1  lock cmpxchg [rax], rdx   5  2.84%\n'))
        self.assertTrue(has_sampled_instruction(self.HEADER + '  +0x1e  e8 00 00 00 00  call 0x12   1  0.00%  (!) interpreter call\n'))

    def test_reject_diagnostics_and_unsampled_rows(self):
        for report in ('  the machine code wasn\'t captured',
                       '  no samples at any instruction in that range',
                       self.HEADER, self.HEADER + '  +0x0  90  nop   0  0.00%',
                       self.HEADER + '  +0x0     nop   5  2.84%',
                       '  +0x0  90  nop   5  2.84%'):
            with self.subTest(report=report):
                self.assertFalse(has_sampled_instruction(report))


if __name__ == '__main__':
    unittest.main()
