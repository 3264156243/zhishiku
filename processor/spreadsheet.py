"""Shared passive XLSX display and visibility rules; no formula or macro evaluation."""
from contextlib import contextmanager
from datetime import date, datetime, time, timedelta
from decimal import Decimal, InvalidOperation, ROUND_HALF_UP, localcontext
import math
import re
import zipfile

POLICY = 'visible-cached-display-v1'
POLICY_NOTICE = '仅导入可见工作表、行和列；隐藏内容不参与检索'
MAX_CELLS = 2_000_000
MAX_MERGES = 10_000


class UnsupportedFormat(ValueError):
    pass


def sections(value):
    parts, current, quoted, escaped = [], '', False, False
    for char in value:
        if char == ';' and not quoted and not escaped:
            parts.append(current)
            current = ''
        else:
            current += char
        if char == '"' and not escaped:
            quoted = not quoted
        escaped = char == '\\' and not escaped
    if quoted or escaped:
        raise UnsupportedFormat()
    parts.append(current)
    if len(parts) > 4:
        raise UnsupportedFormat()
    return parts


def tokens(pattern):
    result, index = [], 0
    if len(pattern) > 512:
        raise UnsupportedFormat()
    while index < len(pattern):
        char = pattern[index]
        if char == '"':
            end = pattern.find('"', index + 1)
            if end < 0:
                raise UnsupportedFormat()
            result.append(('literal', pattern[index + 1:end]))
            index = end + 1
        elif char == '\\':
            if index + 1 >= len(pattern):
                raise UnsupportedFormat()
            result.append(('literal', pattern[index + 1]))
            index += 2
        elif char in '_*':
            if index + 1 >= len(pattern):
                raise UnsupportedFormat()
            index += 2  # Excel column padding affects layout, not the displayed value.
        elif char == '[':
            end = pattern.find(']', index + 1)
            if end < 0:
                raise UnsupportedFormat()
            tag = pattern[index + 1:end]
            if re.fullmatch(r'(?:Black|Blue|Cyan|Green|Magenta|Red|White|Yellow|Color\d+)', tag, re.I):
                pass
            elif tag.startswith('$'):
                currency = tag[1:].split('-', 1)[0]
                result.append(('literal', currency))
            else:
                raise UnsupportedFormat()
            index = end + 1
        else:
            result.append(('symbol', char))
            index += 1
    return result


def plain(value):
    if isinstance(value, bool):
        return 'TRUE' if value else 'FALSE'
    if isinstance(value, (datetime, date, time)):
        return value.isoformat(sep=' ') if isinstance(value, datetime) else value.isoformat()
    if isinstance(value, float):
        if not math.isfinite(value):
            return '[非有限数值]'
        return str(int(value)) if value.is_integer() else str(value)
    return str(value)


def number_display(value, pattern):
    parts = sections(pattern)
    negative = value < 0
    selected = parts[2] if value == 0 and len(parts) > 2 else parts[1] if negative and len(parts) > 1 else parts[0]
    items = tokens(selected)
    placeholders = [index for index, (kind, char) in enumerate(items) if kind == 'symbol' and char in '#0?']
    if not placeholders:
        if any(kind == 'symbol' and (char.isascii() and char.isalpha() or char in '?@') for kind, char in items):
            raise UnsupportedFormat()
        return ''.join(char for _, char in items)
    first, last = placeholders[0], placeholders[-1]
    while last + 1 < len(items) and items[last + 1] == ('symbol', ','):
        last += 1
    numeric = ''.join(char for _, char in items[first:last + 1])
    if any(kind != 'symbol' for kind, _ in items[first:last + 1]):
        raise UnsupportedFormat()
    scale = len(numeric) - len(numeric.rstrip(','))
    numeric = numeric.rstrip(',')
    match = re.fullmatch(r'([#0]+(?:,[#0]{3})*)(?:\.([#0]+))?', numeric)
    if (not match or '0' not in match[1] or len(match[2] or '') > 12 or scale > 4
            or match[1].count('0') > 32 or not re.fullmatch(r'0*#*', match[2] or '')):
        raise UnsupportedFormat()
    prefix, suffix = items[:first], items[last + 1:]
    symbols = [char for kind, char in prefix + suffix if kind == 'symbol']
    if any(char.isascii() and char.isalpha() or char in '?@.,' for char in symbols) or symbols.count('%') > 1:
        raise UnsupportedFormat()
    percent = symbols.count('%')
    with localcontext() as context:
        context.prec = 340
        numeric_value = abs(Decimal(str(value))) * (100 ** percent) / (1000 ** scale)
        decimals = match[2] or ''
        rounded = numeric_value.quantize(Decimal(1).scaleb(-len(decimals)), rounding=ROUND_HALF_UP)
        integer, _, fraction = format(rounded, 'f').partition('.')
        integer = integer.zfill(match[1].count('0'))
        if ',' in match[1]:
            remainder = len(integer) % 3
            groups = [integer[:remainder]] if remainder else []
            groups.extend(integer[index:index + 3] for index in range(remainder, len(integer), 3))
            integer = ','.join(groups)
        optional = len(decimals) - len(decimals.rstrip('#'))
        if optional:
            trim = min(optional, len(fraction) - len(fraction.rstrip('0')))
            fraction = fraction[:-trim] if trim else fraction
        displayed = integer + ('.' + fraction if fraction else '')
    sign = '-' if negative and len(parts) < 2 else ''
    return sign + ''.join(char for _, char in prefix) + displayed + ''.join(char for _, char in suffix)


def date_display(value, pattern):
    if isinstance(value, timedelta):
        if pattern.lower() != '[h]:mm:ss':
            raise UnsupportedFormat()
        seconds = int(value.total_seconds())
        return f'{seconds // 3600}:{seconds % 3600 // 60:02d}:{seconds % 60:02d}'
    items = tokens(sections(pattern)[0])
    expanded, index = [], 0
    while index < len(items):
        kind, char = items[index]
        if kind == 'symbol' and char.lower() in 'ymdhs':
            run = char.lower()
            while index + 1 < len(items) and items[index + 1][0] == 'symbol' and items[index + 1][1].lower() == char.lower():
                index += 1
                run += char.lower()
            expanded.append(('date', run))
        elif kind == 'symbol' and char.isascii() and char.isalpha():
            raise UnsupportedFormat()
        else:
            expanded.append(('literal', char))
        index += 1
    pieces = []
    for index, (kind, token) in enumerate(expanded):
        if kind == 'literal':
            pieces.append(token)
            continue
        before = next((part[1] for part in reversed(expanded[:index]) if part[0] == 'date'), '')
        after = next((part[1] for part in expanded[index + 1:] if part[0] == 'date'), '')
        minute = token.startswith('m') and (before.startswith('h') or after.startswith('s'))
        field = ('minute' if minute else {'y': 'year', 'm': 'month', 'd': 'day', 'h': 'hour', 's': 'second'}[token[0]])
        if len(token) > (4 if field == 'year' else 2) or not hasattr(value, field):
            raise UnsupportedFormat()
        number = getattr(value, field)
        if field == 'year' and len(token) == 2:
            number %= 100
        pieces.append(str(number).zfill(len(token)))
    return ''.join(pieces)


def display(value, pattern):
    if value is None:
        return '', False
    if isinstance(value, bool) or isinstance(value, str):
        return plain(value), False
    if isinstance(value, float) and not math.isfinite(value):
        return '[非有限数值]', True
    try:
        if not pattern or pattern.lower() == 'general':
            return plain(value), False
        if isinstance(value, (datetime, date, time, timedelta)):
            return date_display(value, pattern), False
        if isinstance(value, (int, float, Decimal)):
            return number_display(value, pattern), False
    except (UnsupportedFormat, InvalidOperation, OverflowError, ValueError):
        return plain(value), True
    return plain(value), True


class SheetView:
    def __init__(self, values, formulas, warn):
        from parsing import ParseFailure
        from openpyxl.utils import column_index_from_string
        self.sheet, self.formulas, self.warn = values, formulas, warn
        if values.max_row * values.max_column > MAX_CELLS or len(values.merged_cells.ranges) > MAX_MERGES:
            raise ParseFailure('CELL_LIMIT', '工作表范围或合并区域过大，请清理无效区域或拆分资料')
        self.hidden = [(item.min or column_index_from_string(item.index), item.max or column_index_from_string(item.index))
                       for item in values.column_dimensions.values() if item.hidden]
        self.merges = sorted(values.merged_cells.ranges, key=lambda item: (item.min_row, item.min_col))
        self.anchors = {item.start_cell.coordinate: item for item in self.merges}
        if any(item.hidden for item in values.row_dimensions.values()) or self.hidden:
            warn('已按导入策略跳过隐藏行或列')

    def visible(self, row, column):
        dimension = self.sheet.row_dimensions.get(row)
        return not (dimension and dimension.hidden) and not any(start <= column <= end for start, end in self.hidden)

    def cell(self, row, column):
        value = self.sheet.cell(row, column)
        source = self.formulas.cell(row, column)
        if source.data_type == 'f' and value.value is None:
            self.warn('存在公式缓存不可用的单元格，未执行公式或宏计算')
            return '[公式缓存不可用]'
        displayed, fallback = display(value.value, source.number_format)
        if fallback:
            self.warn('存在暂不支持的显示格式，已保留原始值，请对照原件核查单位及格式')
        return displayed

    def rows(self):
        from openpyxl.cell.cell import MergedCell
        nearest = {}
        active_headers = {}
        for row in self.sheet:
            row_number = row[0].row
            pieces, pending = [], []
            header_row = True
            for cell in row:
                if isinstance(cell, MergedCell) or not self.visible(cell.row, cell.column):
                    continue
                value = self.cell(cell.row, cell.column)
                if not value:
                    continue
                # Numeric/date/formula records and long notes are data, not column headers.
                # Never copy a preceding quarter or amount into the next record's context.
                if (not isinstance(cell.value, str)
                        or self.formulas.cell(cell.row, cell.column).data_type == 'f'
                        or len(value) > 120
                        or re.fullmatch(r'\s*[-+]?\d+(?:[.,]\d+)*\s*', value)):
                    header_row = False
                merged = self.anchors.get(cell.coordinate)
                address = str(merged) if merged else cell.coordinate
                context = []
                if cell.column in nearest:
                    position, text = nearest[cell.column]
                    context.append(f'上方{position}={text}')
                for position, text in active_headers.get(cell.column, [])[-2:]:
                    if f'上方{position}={text}' not in context:
                        context.append(f'合并{position}={text}')
                pieces.append(f'{address}={value}' + ('〔' + '；'.join(context) + '〕' if context else ''))
                if isinstance(cell.value, str) and self.formulas.cell(cell.row, cell.column).data_type != 'f':
                    text = value[:120] + ('…' if len(value) > 120 else '')
                    pending.append((cell.column, address, text, merged))
            for column, address, text, merged in pending:
                if not header_row:
                    continue
                nearest[column] = (address, text)
                if merged:
                    for number in range(merged.min_col, merged.max_col + 1):
                        if self.visible(row_number, number):
                            active_headers.setdefault(number, []).append((address, text))
                            active_headers[number] = active_headers[number][-2:]
            if pieces:
                yield f'{row[0].coordinate}:{row[-1].coordinate}', ' | '.join(pieces)


@contextmanager
def open_workbook(path, warn):
    import openpyxl
    from parsing import ParseFailure
    with zipfile.ZipFile(path) as archive:
        names = [name.lower() for name in archive.namelist()]
        if any(name == 'xl/vbaproject.bin' or name.startswith('xl/macrosheets/') for name in names):
            raise ParseFailure('MACRO_CONTENT', '文件包含宏或宏表，请另存为不含宏的XLSX')
    values = openpyxl.load_workbook(path, data_only=True, read_only=False, keep_links=False)
    formulas = None
    try:
        formulas = openpyxl.load_workbook(path, data_only=False, read_only=False, keep_links=False)
        warn(POLICY_NOTICE)
        if any(sheet.sheet_state != 'visible' for sheet in values):
            warn('已按导入策略跳过隐藏工作表')
        yield [SheetView(sheet, formulas[sheet.title], warn) for sheet in values if sheet.sheet_state == 'visible']
    finally:
        values.close()
        if formulas is not None:
            formulas.close()
