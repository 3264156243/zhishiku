import unittest
from evaluate_ocr import edit_distance, measure, normalize


class OcrEvaluationTest(unittest.TestCase):
    def test_insert_delete_substitute_and_empty_ocr_output(self):
        self.assertEqual(0, edit_distance('合同500', '合同500'))
        self.assertEqual(1, edit_distance('合同500', '合同50'))
        self.assertEqual(1, edit_distance('合同500', '合同500元'))
        self.assertEqual(1, edit_distance('合同500', '合同600'))
        self.assertEqual(1, measure('合同500', '')['cer'])
        self.assertGreater(measure('a', 'abc')['cer'], 1)

    def test_normalization_retains_meaningful_digits_case_and_punctuation(self):
        self.assertEqual('金额:500元Amount', normalize('金额： ５００元\nAmount'))
        self.assertNotEqual(normalize('500'), normalize('5000'))
        self.assertNotEqual(normalize('Amount:'), normalize('amount'))


if __name__ == '__main__':
    unittest.main()
