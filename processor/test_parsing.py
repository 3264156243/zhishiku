import tempfile
import unittest
import zipfile
from pathlib import Path
from parsing import ParseFailure, parse_document
from source_preview import preview_document


def make_fixtures(folder):
    from docx import Document
    from openpyxl import Workbook
    from pptx import Presentation
    from pptx.util import Inches
    from PIL import Image, ImageDraw, ImageFont
    document = Document()
    document.add_paragraph('差旅住宿上限500元，需部门审批。')
    document.add_table(rows=1, cols=1).cell(0, 0).text = '审批责任人'
    document.save(folder / '制度.docx')
    workbook = Workbook()
    sheet = workbook.active
    sheet.title = '费用标准'
    sheet['A1'] = '住宿500元'
    sheet.merge_cells('A1:B1')
    sheet['A2'] = '=1+1'
    sheet['A3'] = '隐藏行内容'
    sheet.row_dimensions[3].hidden = True
    workbook.create_sheet('隐藏资料').sheet_state = 'hidden'
    workbook['隐藏资料']['A1'] = '保密隐藏内容'
    workbook.save(folder / '标准.xlsx')
    slides = Presentation()
    slide = slides.slides.add_slide(slides.slide_layouts[6])
    slide.shapes.add_textbox(Inches(1), Inches(1), Inches(7), Inches(2)).text = '研发知识分享流程'
    slides.save(folder / '培训.pptx')
    image = Image.new('RGB', (1000, 240), 'white')
    draw = ImageDraw.Draw(image)
    font = ImageFont.truetype('C:/Windows/Fonts/msyh.ttc', 48)
    draw.text((30, 60), '企业知识库 测试 500元', fill='black', font=font)
    image.save(folder / '扫描.png')
    image.save(folder / '扫描.jpg', quality=95)
    image.save(folder / '扫描.pdf', resolution=120)
    Image.new('RGB', (260, 180), '#65a09a').save(folder / '无字照片.png')
    # A small text PDF with an explicit page position.
    content = b'BT /F1 20 Tf 40 100 Td (Travel policy 500) Tj ET'
    objects = [b'<< /Type /Catalog /Pages 2 0 R >>',
               b'<< /Type /Pages /Kids [3 0 R] /Count 1 >>',
               b'<< /Type /Page /Parent 2 0 R /MediaBox [0 0 500 200] /Resources << /Font << /F1 4 0 R >> >> /Contents 5 0 R >>',
               b'<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>',
               b'<< /Length ' + str(len(content)).encode() + b' >>\nstream\n' + content + b'\nendstream']
    pdf = bytearray(b'%PDF-1.4\n')
    offsets = [0]
    for number, value in enumerate(objects, 1):
        offsets.append(len(pdf))
        pdf.extend(str(number).encode() + b' 0 obj\n' + value + b'\nendobj\n')
    xref = len(pdf)
    pdf.extend(b'xref\n0 6\n0000000000 65535 f \n')
    for offset in offsets[1:]:
        pdf.extend(f'{offset:010d} 00000 n \n'.encode())
    pdf.extend(f'trailer\n<< /Size 6 /Root 1 0 R >>\nstartxref\n{xref}\n%%EOF'.encode())
    (folder / '文字.pdf').write_bytes(pdf)
    make_page_fixtures(folder)


def make_page_fixtures(folder):
    from pypdf import PdfReader, PdfWriter
    from pypdf.generic import NameObject, NumberObject
    source = PdfReader(folder / '文字.pdf')
    for broken in (False, True):
        writer = PdfWriter()
        writer.add_page(source.pages[0])
        middle = writer.add_blank_page(width=500, height=200)
        if broken:
            middle[NameObject('/Contents')] = NumberObject(42)
        writer.add_page(source.pages[0])
        with (folder / ('损坏第二页.pdf' if broken else '三页完整.pdf')).open('wb') as stream:
            writer.write(stream)
    blank = PdfWriter()
    blank.add_blank_page(width=260, height=180)
    with (folder / '空白页面.pdf').open('wb') as stream:
        blank.write(stream)


class ParsingTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.directory = tempfile.TemporaryDirectory(prefix='zhixu-parser-test-')
        cls.folder = Path(cls.directory.name)
        make_fixtures(cls.folder)

    @classmethod
    def tearDownClass(cls):
        cls.directory.cleanup()

    def test_docx_locations(self):
        result = parse_document(self.folder / '制度.docx', 'docx')
        self.assertIn('500', result['segments'][0]['text'])
        self.assertTrue(any(item['cell'] == 'R1C1' for item in result['segments']))

    def test_xlsx_locations_hidden_and_formula(self):
        result = parse_document(self.folder / '标准.xlsx', 'xlsx')
        text = str(result['segments'])
        self.assertIn('A1:B1', text)
        self.assertIn('公式缓存不可用', text)
        self.assertNotIn('隐藏行内容', text)
        self.assertNotIn('保密隐藏内容', text)
        self.assertEqual('费用标准', result['segments'][0]['sheet'])

    def test_pptx_page(self):
        self.assertEqual(1, parse_document(self.folder / '培训.pptx', 'pptx')['segments'][0]['page'])

    def test_pdf_text_page(self):
        result = parse_document(self.folder / '文字.pdf', 'pdf')
        self.assertIn('Travel policy 500', result['segments'][0]['text'])
        self.assertEqual(1, result['segments'][0]['page'])

    def test_damaged_middle_page_does_not_discard_following_pages(self):
        result = parse_document(self.folder / '损坏第二页.pdf', 'pdf')
        self.assertEqual(['TEXT', 'FAILED', 'TEXT'], [page['state'] for page in result['pages']])
        self.assertEqual([1, 3], [segment['page'] for segment in result['segments']])
        self.assertEqual('PAGE_ERROR', result['pages'][1]['code'])
        self.assertNotIn('42', str(result['pages']))

    def test_valid_blank_pdf_page_is_reported_without_fabricated_text(self):
        result = parse_document(self.folder / '空白页面.pdf', 'pdf')
        self.assertEqual([], result['segments'])
        self.assertEqual([dict(page=1, state='NO_TEXT', code=None)], result['pages'])

    def test_successful_page_report_includes_blank_pages(self):
        result = parse_document(self.folder / '三页完整.pdf', 'pdf')
        self.assertEqual(['TEXT', 'NO_TEXT', 'TEXT'], [page['state'] for page in result['pages']])

    def test_global_content_limit_cannot_be_bypassed_by_page_error_recovery(self):
        from unittest.mock import patch
        with patch('parsing.MAX_CHARACTERS', 30):
            with self.assertRaises(ParseFailure) as error:
                parse_document(self.folder / '三页完整.pdf', 'pdf')
        self.assertEqual('CONTENT_LIMIT', error.exception.code)

    def test_local_ocr_png_jpg_and_pdf(self):
        for filename, extension in [('扫描.png', 'png'), ('扫描.jpg', 'jpg'), ('扫描.pdf', 'pdf')]:
            with self.subTest(filename=filename):
                result = parse_document(self.folder / filename, extension)
                self.assertIn('500', ''.join(item['text'] for item in result['segments']))
                self.assertTrue(all(item['confidence'] is not None for item in result['segments']))

    def test_blank_picture_retains_a_valid_preview_without_body_text(self):
        from base64 import b64decode
        image = self.folder / '无字照片.png'
        result = parse_document(image, 'png')
        self.assertEqual(result['segments'], [])
        self.assertTrue(any('可正常审核发布' in warning for warning in result['warnings']))
        rendered = preview_document(image, 'png', 1)
        self.assertEqual(1, rendered['pages'])
        self.assertTrue(b64decode(rendered['image']).startswith(b'\x89PNG'))

    def test_office_source_viewers_render_structure_and_skip_hidden_sheet_content(self):
        word = preview_document(self.folder / '制度.docx', 'docx', 1)
        self.assertIn('<table>', word['html'])
        self.assertIn('审批责任人', word['html'])
        sheet = preview_document(self.folder / '标准.xlsx', 'xlsx', 1)
        self.assertIn('colspan="2">住宿500元</td>', sheet['html'])
        self.assertNotIn('隐藏行内容', sheet['html'])
        self.assertNotIn('保密隐藏内容', sheet['html'])
        self.assertEqual(1, sheet['pages'])
        deck = preview_document(self.folder / '培训.pptx', 'pptx', 1)
        self.assertIn('class="slide"', deck['html'])
        self.assertIn('研发知识分享流程', deck['html'])

    def test_pdf_source_preview_rejects_nonexistent_page(self):
        self.assertEqual(1, preview_document(self.folder / '文字.pdf', 'pdf', 1)['pages'])
        with self.assertRaises(ParseFailure) as caught:
            preview_document(self.folder / '文字.pdf', 'pdf', 2)
        self.assertEqual('PREVIEW_PAGE', caught.exception.code)

    def test_encrypted_pdf(self):
        from pypdf import PdfReader, PdfWriter
        writer = PdfWriter()
        writer.append(PdfReader(self.folder / '文字.pdf'))
        writer.encrypt('test-only')
        writer.write(self.folder / '加密.pdf')
        with self.assertRaises(ParseFailure) as caught:
            parse_document(self.folder / '加密.pdf', 'pdf')
        self.assertEqual('PROTECTED_FILE', caught.exception.code)

    def test_xml_entity_rejected(self):
        file = self.folder / 'unsafe.docx'
        with zipfile.ZipFile(file, 'w') as archive:
            archive.writestr('word/document.xml', '<!DOCTYPE x [<!ENTITY x "value">]><x/>')
        with self.assertRaises(ParseFailure) as caught:
            parse_document(file, 'docx')
        self.assertEqual('UNSAFE_XML', caught.exception.code)


if __name__ == '__main__':
    unittest.main()
