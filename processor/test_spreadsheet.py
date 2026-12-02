from datetime import datetime, timedelta
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch
import zipfile
from xml.etree import ElementTree as ET

from parsing import ParseFailure, parse_document
from source_preview import preview_document
from spreadsheet import display, POLICY_NOTICE


def make_spreadsheet_fixtures(folder):
    from openpyxl import Workbook
    book = Workbook()
    book.active.title = '说明'
    book.active['A1'] = '经营报表说明：金额按单元格显示单位阅读。'
    sheet = book.create_sheet('销售表')
    sheet.merge_cells('A1:F1')
    sheet['A1'] = '2026经营报表'
    sheet.merge_cells('A2:A3')
    sheet['A2'] = '年份'
    sheet.merge_cells('B2:B3')
    sheet['B2'] = '季度'
    sheet.merge_cells('C2:D2')
    sheet['C2'] = '经营指标'
    sheet['C3'], sheet['D3'], sheet['E3'], sheet['F3'] = '收入（万元）', '利润率', '结算日期', '订单号'
    for row, quarter, amount in [(4, 'Q1', 12500.5), (5, 'Q2', '=10000+2500.75'), (12, 'Q4', 7777.7)]:
        sheet.cell(row, 1, 2026)
        sheet.cell(row, 2, quarter)
        sheet.cell(row, 3, amount).number_format = '#,##0.00"万元"'
        sheet.cell(row, 4, 0.125).number_format = '0.0%'
        sheet.cell(row, 5, datetime(2026, 3, 31)).number_format = 'yyyy"年"m"月"d"日"'
        sheet.cell(row, 6, 7).number_format = '000000'
    sheet.column_dimensions.group('G', 'I', hidden=True)
    sheet['G4'], sheet['H4'], sheet['I4'] = 'HIDDEN_GROUP_G_128', 'HIDDEN_GROUP_H_128', 'HIDDEN_GROUP_I_128'
    sheet['A6'] = 'HIDDEN_ROW_128'
    sheet.row_dimensions[6].hidden = True
    sheet.merge_cells('A8:C9')
    sheet['A8'] = 'HIDDEN_MERGE_ANCHOR_128'
    sheet.row_dimensions[8].hidden = True
    sheet['J4'] = 'VISIBLE_J_128'
    book.create_sheet('隐藏内部表').sheet_state = 'hidden'
    book['隐藏内部表']['A1'] = 'HIDDEN_SHEET_128'
    book.create_sheet('不可见内部表').sheet_state = 'veryHidden'
    book['不可见内部表']['A1'] = 'VERY_HIDDEN_SHEET_128'
    target = folder / '经营报表.xlsx'
    book.save(target)
    # Fixed cached formula value, as produced by a spreadsheet application; no formula engine runs.
    patched = {}
    namespace = '{http://schemas.openxmlformats.org/spreadsheetml/2006/main}'
    with zipfile.ZipFile(target) as archive:
        for item in archive.infolist():
            data = archive.read(item)
            if item.filename == 'xl/worksheets/sheet2.xml':
                xml = ET.fromstring(data)
                cell = next(cell for cell in xml.iter(namespace + 'c') if cell.get('r') == 'C5')
                cell.find(namespace + 'v').text = '12500.75'
                data = ET.tostring(xml, encoding='utf-8', xml_declaration=True)
            patched[item.filename] = data
    with zipfile.ZipFile(target, 'w', zipfile.ZIP_DEFLATED) as archive:
        for name, data in patched.items():
            archive.writestr(name, data)
    empty = Workbook()
    empty.active.title = '待计算表'
    empty.active['A1'] = '缓存核查'
    empty.active['B2'] = '=企业收入宏()'
    empty.active['C2'] = '=WEBSERVICE("http://127.0.0.1:19128/must-not-run")'
    empty.save(folder / '公式无缓存.xlsx')
    for name in ['伪装宏.xlsx', '伪装宏表.xlsx']:
        with zipfile.ZipFile(folder / '公式无缓存.xlsx') as original, zipfile.ZipFile(folder / name, 'w', zipfile.ZIP_DEFLATED) as archive:
            for item in original.infolist():
                archive.writestr(item.filename, original.read(item))
            part = 'xl/vbaProject.bin' if name == '伪装宏.xlsx' else 'xl/macrosheets/sheet1.xml'
            archive.writestr(part, b'synthetic macro canary' if part.endswith('.bin') else b'<worksheet/>')


class SpreadsheetDisplayTest(unittest.TestCase):
    def test_numbers_units_percent_currency_padding_and_scaling(self):
        for value, pattern, expected in [
            (12500.5, '#,##0.00"万元"', '12,500.50万元'), (0.125, '0.0%', '12.5%'),
            (7, '000000', '000007'), (500, '[$¥-804]#,##0.00', '¥500.00'),
            (-1250.5, '#,##0.00;[Red](#,##0.00)', '(1,250.50)'),
            (12500000, '0.00,,"百万"', '12.50百万'), (2.345, '0.00', '2.35'),
            (1.2, '0.##', '1.2'), (0, '0.00;[Red](0.00);"—"', '—'),
            (False, 'General', 'FALSE'), (0, 'General', '0')]:
            with self.subTest(pattern=pattern):
                self.assertEqual((expected, False), display(value, pattern))

    def test_numeric_dates_time_and_elapsed_hours(self):
        self.assertEqual(('2026年3月31日', False), display(datetime(2026, 3, 31), 'yyyy"年"m"月"d"日"'))
        self.assertEqual(('2026-03-31 14:05:09', False), display(datetime(2026, 3, 31, 14, 5, 9), 'yyyy-mm-dd hh:mm:ss'))
        self.assertEqual(('25:02:03', False), display(timedelta(hours=25, minutes=2, seconds=3), '[h]:mm:ss'))

    def test_unsupported_formats_are_explicit_fallback_not_silent_rounding(self):
        for pattern in ['0.00E+00', '# ?/?', '[>=10]0.0;0.00', '0.0000000000000000000000', '.00', '#']:
            self.assertEqual(('1.2345', True), display(1.2345, pattern))
        self.assertEqual(('[非有限数值]', True), display(float('nan'), 'General'))


class SpreadsheetStructureTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.temp = tempfile.TemporaryDirectory(prefix='zhixu-spreadsheet-')
        cls.folder = Path(cls.temp.name)
        make_spreadsheet_fixtures(cls.folder)

    @classmethod
    def tearDownClass(cls):
        cls.temp.cleanup()

    def test_display_units_cached_formula_and_source_row_are_preserved(self):
        result = parse_document(self.folder / '经营报表.xlsx', 'xlsx')
        row = next(part for part in result['segments'] if part['sheet'] == '销售表' and part['cell'] == 'A4:J4')
        self.assertEqual(2, row['page'])
        self.assertIn('C4=12,500.50万元', row['text'])
        self.assertIn('D4=12.5%', row['text'])
        self.assertIn('E4=2026年3月31日', row['text'])
        self.assertIn('F4=000007', row['text'])
        self.assertIn('上方C3=收入（万元）', row['text'])
        self.assertIn('合并C2:D2=经营指标', row['text'])
        cached = next(part for part in result['segments'] if part['sheet'] == '销售表' and part['cell'] == 'A5:J5')
        self.assertIn('C5=12,500.75万元', cached['text'])

    def test_hidden_groups_rows_sheets_and_merged_anchors_never_enter_body_or_preview(self):
        result = parse_document(self.folder / '经营报表.xlsx', 'xlsx')
        preview = preview_document(self.folder / '经营报表.xlsx', 'xlsx', 2)
        self.assertNotIn('HIDDEN_', str(result['segments']))
        self.assertNotIn('HIDDEN_', preview['html'])
        self.assertNotIn('隐藏内部表', str(result))
        self.assertEqual(2, preview['pages'])
        self.assertIn('VISIBLE_J_128', preview['html'])
        self.assertIn(POLICY_NOTICE, result['warnings'])
        self.assertTrue(any('跳过隐藏工作表' in warning for warning in result['warnings']))

    def test_preview_uses_same_display_values_and_merge_spans(self):
        preview = preview_document(self.folder / '经营报表.xlsx', 'xlsx', 2)
        self.assertIn('12,500.50万元', preview['html'])
        self.assertIn('12.5%', preview['html'])
        self.assertIn('rowspan="2" colspan="1">年份', preview['html'])
        self.assertIn('rowspan="1" colspan="2">经营指标', preview['html'])
        self.assertEqual('销售表', preview['title'])

    def test_first_and_last_rows_keep_column_associations(self):
        result = parse_document(self.folder / '经营报表.xlsx', 'xlsx')
        parts = [part for part in result['segments'] if part['sheet'] == '销售表']
        self.assertTrue(parts[0]['text'].startswith('A1:F1=2026经营报表'))
        last = parts[-1]
        self.assertEqual('A12:J12', last['cell'])
        self.assertIn('B12=Q4', last['text'])
        self.assertIn('C12=7,777.70万元', last['text'])
        self.assertIn('D12=12.5%', last['text'])
        self.assertNotIn('C12=12.5%', last['text'])

    def test_data_values_and_long_notes_do_not_replace_column_headers(self):
        from openpyxl import Workbook
        workbook = Workbook()
        sheet = workbook.active
        sheet.title = '季度收入'
        sheet.append(['年份', '季度', '备注', '营业收入'])
        sheet.append([2026, 'Q1', '说明' * 200, 12500.50])
        sheet.append([2026, 'Q2', '第二季度记录', 23000.75])
        path = self.folder / '相邻季度.xlsx'
        workbook.save(path)
        result = parse_document(path, 'xlsx')
        row = next(item for item in result['segments'] if item['cell'] == 'A3:D3')
        self.assertIn('B3=Q2〔上方B1=季度〕', row['text'])
        self.assertNotIn('上方B2=Q1', row['text'])
        self.assertNotIn('上方C2=', row['text'])
        self.assertIn('上方D1=营业收入', row['text'])

    def test_missing_formula_cache_is_marked_without_running_formula_or_http(self):
        with patch('urllib.request.urlopen', side_effect=AssertionError('No formula networking')):
            result = parse_document(self.folder / '公式无缓存.xlsx', 'xlsx')
            preview = preview_document(self.folder / '公式无缓存.xlsx', 'xlsx', 1)
        self.assertIn('[公式缓存不可用]', str(result['segments']))
        self.assertIn('[公式缓存不可用]', preview['html'])
        self.assertNotIn('WEBSERVICE', str(result['segments']) + preview['html'])
        self.assertTrue(any('未执行公式或宏' in warning for warning in result['warnings']))

    def test_macro_disguised_as_xlsx_is_rejected_by_parser_and_preview(self):
        for name in ['伪装宏.xlsx', '伪装宏表.xlsx']:
            for action in [lambda: parse_document(self.folder / name, 'xlsx'), lambda: preview_document(self.folder / name, 'xlsx', 1)]:
                with self.assertRaises(ParseFailure) as caught:
                    action()
                self.assertEqual('MACRO_CONTENT', caught.exception.code)

    def test_large_dimensions_are_rejected_by_both_paths(self):
        with patch('spreadsheet.MAX_CELLS', 2):
            for action in [lambda: parse_document(self.folder / '经营报表.xlsx', 'xlsx'),
                           lambda: preview_document(self.folder / '经营报表.xlsx', 'xlsx', 2)]:
                with self.assertRaises(ParseFailure) as caught:
                    action()
                self.assertEqual('CELL_LIMIT', caught.exception.code)


if __name__ == '__main__':
    unittest.main()
