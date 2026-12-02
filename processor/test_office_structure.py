import tempfile
import unittest
import warnings
import zipfile
from pathlib import Path
from unittest.mock import patch

from parsing import ParseFailure, check_office, parse_document
from source_preview import preview_document


def make_structure_fixtures(folder):
    from docx import Document
    from docx.enum.style import WD_STYLE_TYPE
    from pptx import Presentation
    from pptx.util import Inches
    document = Document()
    document.add_heading('1 入职资料', level=1)
    document.add_paragraph('先阅读制度。')
    table = document.add_table(rows=2, cols=2)
    table.cell(0, 0).merge(table.cell(0, 1)).text = '合并表头仅一次'
    cell = table.cell(1, 0)
    cell.text = '嵌套表格前'
    nested = cell.add_table(rows=1, cols=1)
    nested.cell(0, 0).text = '嵌套审批金额500元'
    cell.add_paragraph('嵌套表格后')
    table.cell(1, 1).text = '第二列不串列'
    style = document.styles.add_style('企业自定义标题', WD_STYLE_TYPE.PARAGRAPH)
    style.base_style = document.styles['Heading 2']
    document.add_paragraph('1.1 测试结论', style=style)
    document.add_paragraph('末尾正文。')
    document.save(folder / '结构.docx')
    deck = Presentation()
    for _ in range(3):
        deck.slides.add_slide(deck.slide_layouts[6])
    group = deck.slides[2].shapes.add_group_shape()
    group.shapes.add_textbox(Inches(1), Inches(1), Inches(6), Inches(1)).text = '第三页测试结论：通过'
    nested_group = group.shapes.add_group_shape()
    nested_group.shapes.add_textbox(Inches(2), Inches(3), Inches(4), Inches(1)).text = '组合中的明细500元'
    deck.save(folder / '组合.pptx')


class OfficeStructureTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory(prefix='zhixu-office-structure-')
        self.folder = Path(self.temp.name)
        make_structure_fixtures(self.folder)

    def tearDown(self):
        self.temp.cleanup()

    def test_nested_docx_order_headings_and_merged_cells(self):
        result = parse_document(self.folder / '结构.docx', 'docx')
        segments = result['segments']
        values = [part['text'] for part in segments]
        self.assertEqual(values, ['1 入职资料', '先阅读制度。', '合并表头仅一次', '嵌套表格前',
                                  '嵌套审批金额500元', '嵌套表格后', '第二列不串列', '1.1 测试结论', '末尾正文。'])
        self.assertTrue(segments[0]['label'].startswith('标题1'))
        self.assertTrue(segments[-2]['label'].startswith('标题2'))
        self.assertEqual('R2C1/R1C1', segments[4]['cell'])
        self.assertTrue(all(part['page'] is None for part in segments))

    def test_docx_preview_contains_nested_order_and_merge_context(self):
        html = preview_document(self.folder / '结构.docx', 'docx', 1)['html']
        self.assertIn('<h1>1 入职资料</h1>', html)
        self.assertIn('<h2>1.1 测试结论</h2>', html)
        self.assertIn('colspan="2"', html)
        self.assertEqual(1, html.count('合并表头仅一次'))
        self.assertLess(html.index('嵌套表格前'), html.index('嵌套审批金额500元'))
        self.assertLess(html.index('嵌套审批金额500元'), html.index('嵌套表格后'))

    def test_grouped_pptx_text_and_preview_keep_the_original_slide_number(self):
        result = parse_document(self.folder / '组合.pptx', 'pptx')
        self.assertEqual([3, 3], [part['page'] for part in result['segments']])
        self.assertIn('文本框1.1', result['segments'][0]['label'])
        self.assertIn('文本框1.2.1', result['segments'][1]['label'])
        html = preview_document(self.folder / '组合.pptx', 'pptx', 3)['html']
        self.assertIn('第三页测试结论：通过', html)
        self.assertIn('组合中的明细500元', html)
        self.assertNotIn('第三页', preview_document(self.folder / '组合.pptx', 'pptx', 1)['html'])

    def test_deep_structure_is_rejected_instead_of_silently_truncated(self):
        with patch('parsing.MAX_STRUCTURE_DEPTH', 0):
            for name, extension in [('结构.docx', 'docx'), ('组合.pptx', 'pptx')]:
                with self.assertRaises(ParseFailure) as caught:
                    parse_document(self.folder / name, extension)
                self.assertEqual('CONTENT_LIMIT', caught.exception.code)
        with patch('source_preview.MAX_STRUCTURE_DEPTH', 0):
            with self.assertRaises(ParseFailure):
                preview_document(self.folder / '结构.docx', 'docx', 1)

    def unsafe(self, name, content=b'fixture'):
        path = self.folder / 'unsafe.docx'
        with zipfile.ZipFile(path, 'w') as archive:
            archive.writestr('[Content_Types].xml', '<Types/>')
            archive.writestr('_rels/.rels', '<Relationships/>')
            archive.writestr('word/document.xml', '<document/>')
            entry = zipfile.ZipInfo('placeholder')
            entry.filename = name
            entry.orig_filename = name
            archive.writestr(entry, content)
        return path

    def test_archive_paths_case_collisions_and_missing_metadata_are_rejected(self):
        for name in ('../escape', '/absolute', 'word/../escape', 'word\\bad', 'word//bad', 'C:bad', 'WORD/document.xml'):
            with self.subTest(name=name), self.assertRaises(ParseFailure):
                check_office(self.unsafe(name))
        path = self.folder / 'missing.docx'
        with zipfile.ZipFile(path, 'w') as archive:
            archive.writestr('word/document.xml', '<document/>')
        with self.assertRaises(ParseFailure):
            check_office(path)

    def test_exact_duplicate_entries_are_rejected(self):
        with warnings.catch_warnings():
            warnings.simplefilter('ignore', UserWarning)
            path = self.unsafe('word/document.xml', b'<different/>')
        with self.assertRaises(ParseFailure):
            check_office(path)

    def test_entry_part_and_total_limits_apply_to_all_resources(self):
        path = self.unsafe('word/media/safe.bin', b'0123456789')
        for name, value in [('MAX_ARCHIVE_ENTRIES', 3), ('MAX_ARCHIVE_PART', 9), ('MAX_ARCHIVE_TOTAL', 25)]:
            with self.subTest(limit=name), patch('parsing.' + name, value), self.assertRaises(ParseFailure) as caught:
                check_office(path)
            self.assertEqual('ARCHIVE_LIMIT', caught.exception.code)

    def test_preview_uses_the_same_xml_security_checks_as_parsing(self):
        path = self.unsafe('word/unsafe.xml', b'<!DOCTYPE x [<!ENTITY x SYSTEM "file:///nonexistent">]><x>&x;</x>')
        for action in (lambda: check_office(path), lambda: preview_document(path, 'docx', 1)):
            with self.assertRaises(ParseFailure) as caught:
                action()
            self.assertEqual('UNSAFE_XML', caught.exception.code)


if __name__ == '__main__':
    unittest.main()
