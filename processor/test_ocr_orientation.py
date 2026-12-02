import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

import numpy as np
from PIL import Image, ImageDraw, ImageFilter, ImageFont
from parsing import ParseFailure, Result, image_text, oriented_ocr, parse_document


REFERENCE = ['企业入职合同 Employment Contract', '员工姓名 Employee Name: 张三',
             '合同金额 Amount: 12500元', '审批部门 Department: 人力资源部']


def make_ocr_fixtures(folder):
    font = ImageFont.truetype('C:/Windows/Fonts/msyh.ttc', 44)
    image = Image.new('RGB', (1400, 650), 'white')
    draw = ImageDraw.Draw(image)
    for index, line in enumerate(REFERENCE):
        draw.text((60, 60 + index * 125), line, font=font, fill='black')
    image.save(folder / '清晰合同.png')
    image.save(folder / '清晰合同.jpg', quality=95)
    image.save(folder / '清晰扫描.pdf', resolution=144)
    for angle in (90, 180, 270):
        image.rotate(angle, expand=True).save(folder / f'旋转{angle}度.png')
    image.resize((112, 52)).resize(image.size).filter(ImageFilter.GaussianBlur(5)).save(folder / '低清合同.png')
    exif = Image.Exif()
    exif[274] = 6
    image.rotate(90, expand=True).save(folder / 'EXIF合同.jpg', exif=exif, quality=95)


def line(text, confidence=0.95, vertical=False):
    box = [[0, 0], [100, 0], [100, 20], [0, 20]]
    if vertical:
        box = [[0, 0], [20, 0], [20, 100], [0, 100]]
    return box, text, confidence


class OcrDirectionUnitTest(unittest.TestCase):
    def test_confident_horizontal_text_uses_one_pass(self):
        calls = []
        def engine(image, **options):
            calls.append(options)
            return [line('正常合同12500元')], None
        lines, angle = oriented_ocr(np.zeros((40, 100, 3)), engine)
        self.assertEqual(0, angle)
        self.assertEqual(1, len(calls))
        self.assertFalse(calls[0]['use_cls'])
        self.assertEqual('正常合同12500元', lines[0][1])

    def test_vertical_boxes_do_not_win_on_confidence_alone(self):
        calls = []
        def engine(image, **options):
            calls.append(image.shape)
            return ([line('逆序识别文字', 0.99, True)] if len(calls) == 1
                    else [line('正确顺序文字12500', 0.97)] if len(calls) == 2 else []), None
        lines, angle = oriented_ocr(np.zeros((40, 100, 3)), engine)
        self.assertEqual(90, angle)
        self.assertEqual('正确顺序文字12500', lines[0][1])
        self.assertEqual(4, len(calls))

    def test_low_confidence_and_ambiguous_direction_do_not_claim_correction(self):
        with patch('parsing._ocr_engine', lambda image, **kwargs: ([line('识别候选12500', 0.72)], None)):
            result = Result()
            image = Image.new('RGB', (100, 40), 'white')
            image.putpixel((10, 10), (0, 0, 0))
            image_text(image, result, '第2页', page=2)
        self.assertEqual('识别候选12500', result.segments[0]['text'])
        self.assertEqual(2, result.segments[0]['page'])
        self.assertEqual(0.72, result.segments[0]['confidence'])
        self.assertTrue(any('低置信度' in warning and '第2页' in warning for warning in result.warnings))
        self.assertFalse(any('旋转' in warning for warning in result.warnings))

    def test_nonfinite_out_of_range_and_invalid_boxes_cannot_enter_body(self):
        for item in [line('bad', float('nan')), line('bad', float('inf')), line('bad', -0.1),
                     line('bad', 1.1), ([[0, 0]], 'bad', 0.9)]:
            with self.subTest(item=item):
                with self.assertRaises(ParseFailure) as caught:
                    oriented_ocr(np.zeros((40, 100, 3)), lambda image, **kwargs: ([item], None))
                self.assertEqual('OCR_RESULT', caught.exception.code)

    def test_uniform_image_skips_engine_and_keeps_empty_body(self):
        with patch('parsing._ocr_engine', side_effect=AssertionError('must not infer')):
            result = Result()
            image_text(Image.new('RGB', (100, 100), 'white'), result, '图片文字', page=1)
        self.assertEqual([], result.segments)
        self.assertTrue(any('未识别到可用文字' in warning for warning in result.warnings))

    def test_very_low_confidence_noise_is_not_published_as_body(self):
        image = Image.new('RGB', (100, 40), 'white')
        image.putpixel((10, 10), (0, 0, 0))
        with patch('parsing._ocr_engine', lambda image, **kwargs: ([line('噪声Co', 0.55)], None)):
            result = Result()
            image_text(image, result, '图片文字', page=1)
        self.assertEqual([], result.segments)
        self.assertTrue(any('忽略' in warning for warning in result.warnings))


class OcrRealDirectionTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.temp = tempfile.TemporaryDirectory(prefix='zhixu-ocr-direction-')
        cls.folder = Path(cls.temp.name)
        make_ocr_fixtures(cls.folder)

    @classmethod
    def tearDownClass(cls):
        cls.temp.cleanup()

    def test_real_quarter_turns_keep_bilingual_text_and_line_order(self):
        for rotation in (90, 180, 270):
            with self.subTest(rotation=rotation):
                path = self.folder / f'旋转{rotation}度.png'
                original = path.read_bytes()
                result = parse_document(path, 'png')
                lines = [part['text'] for part in result['segments']]
                self.assertIn('企业入职合同', lines[0])
                self.assertIn('Employment', lines[0])
                self.assertIn('12500', ''.join(lines))
                self.assertIn('审批部门', lines[-1])
                self.assertTrue(any(f'旋转{360-rotation}°' in warning for warning in result['warnings']))
                self.assertTrue(all(part['page'] == 1 and part['confidence'] is not None for part in result['segments']))
                self.assertEqual(original, path.read_bytes())

    def test_exif_orientation_is_applied_before_recognition(self):
        result = parse_document(self.folder / 'EXIF合同.jpg', 'jpg')
        self.assertIn('企业入职合同', result['segments'][0]['text'])
        self.assertTrue(any('EXIF' in warning for warning in result['warnings']))

    def test_low_resolution_does_not_replace_missing_text_with_reference(self):
        result = parse_document(self.folder / '低清合同.png', 'png')
        self.assertEqual([], result['segments'])
        self.assertTrue(any('清晰度不足' in warning for warning in result['warnings']))
        self.assertTrue(any('可正常审核发布' in warning for warning in result['warnings']))

    def test_scanned_pdf_keeps_page_number_and_amount(self):
        result = parse_document(self.folder / '清晰扫描.pdf', 'pdf')
        self.assertEqual(['TEXT'], [page['state'] for page in result['pages']])
        self.assertTrue(all(part['page'] == 1 for part in result['segments']))
        self.assertIn('12500', ''.join(part['text'] for part in result['segments']))


if __name__ == '__main__':
    unittest.main()
