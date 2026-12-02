"""Bounded, passive previews derived from the submitted originals."""
from base64 import b64encode
from html import escape
from io import BytesIO

from parsing import ParseFailure, check_office, heading_level, MAX_STRUCTURE_DEPTH

MAX_PIXELS = 20_000_000
MAX_HTML = 4_000_000


class Markup:
    def __init__(self):
        self.parts = []
        self.length = 0

    def add(self, value):
        self.length += len(value.encode('utf-8'))
        if self.length > MAX_HTML:
            raise ParseFailure('CONTENT_LIMIT', '本页预览超出大小限制')
        self.parts.append(value)

    def value(self):
        return ''.join(self.parts)


def raster(image, max_edge=1150):
    from PIL import Image
    if image.width * image.height > MAX_PIXELS:
        raise ParseFailure('IMAGE_LIMIT', '图片尺寸超出预览上限')
    image = image.convert('RGBA')
    image.thumbnail((max_edge, max_edge), Image.Resampling.LANCZOS)
    target = BytesIO()
    image.save(target, 'PNG')
    return b64encode(target.getvalue()).decode('ascii')


def picture(data, max_edge=900):
    from PIL import Image, ImageOps
    with Image.open(data) as image:
        if image.width * image.height > MAX_PIXELS:
            raise ParseFailure('IMAGE_LIMIT', '图片尺寸超出预览上限')
        return raster(ImageOps.exif_transpose(image), max_edge)


def pdf_page(path, page):
    import pypdfium2 as pdfium
    pdf = pdfium.PdfDocument(str(path))
    try:
        pages = len(pdf)
        require_page(page, pages)
        source = pdf[page - 1]
        try:
            width, height = source.get_size()
            scale = 1150 / max(width, height)
            bitmap = source.render(scale=scale)
            try:
                return dict(image=raster(bitmap.to_pil()), pages=pages)
            finally:
                bitmap.close()
        finally:
            source.close()
    finally:
        pdf.close()


def require_page(page, count):
    if not 1 <= page <= count:
        raise ParseFailure('PREVIEW_PAGE', '请求的预览页不存在')


def paragraph(p):
    style = p.style.name if p.style else ''
    tag = 'p'
    if style == 'Title':
        tag = 'h1'
    elif (level := heading_level(p)) is not None:
        tag = 'h' + str(min(level, 6))
    runs = []
    for run in p.runs:
        value = escape(run.text)
        if run.bold:
            value = '<strong>' + value + '</strong>'
        if run.italic:
            value = '<em>' + value + '</em>'
        if run.underline:
            value = '<u>' + value + '</u>'
        runs.append(value)
    # Hyperlink runs are interleaved with normal runs. Keep their displayed
    # text in source order and do not emit active navigation.
    if p.text != ''.join(run.text for run in p.runs):
        runs = [escape(p.text)]
    return f'<{tag}>{"".join(runs)}</{tag}>'


def table(rows, get_cell):
    return '<table>' + ''.join(
        '<tr>' + ''.join(f'<td>{get_cell(cell)}</td>' for cell in row.cells) + '</tr>'
        for row in rows
    ) + '</table>'


def word(path, page):
    from docx import Document
    from docx.table import Table
    from docx.text.paragraph import Paragraph

    require_page(page, 1)
    doc = Document(path)
    output = Markup()
    def blocks(parent, depth=0):
        if depth > MAX_STRUCTURE_DEPTH:
            raise ParseFailure('CONTENT_LIMIT', '文档结构层次过深，请拆分资料')
        for block in parent.iter_inner_content():
            if isinstance(block, Paragraph):
                output.add(paragraph(block))
                for item in block._element.xpath('.//a:blip'):
                    relationship = item.get('{http://schemas.openxmlformats.org/officeDocument/2006/relationships}embed')
                    if relationship and relationship in doc.part.related_parts:
                        add_picture(output, doc.part.related_parts[relationship].blob)
            elif isinstance(block, Table):
                rows = [list(row.cells) for row in block.rows]
                positions = {}
                for r, row in enumerate(rows):
                    for c, cell in enumerate(row):
                        positions.setdefault(cell._tc, []).append((r, c))
                seen = set()
                output.add('<table>')
                for row in rows:
                    output.add('<tr>')
                    for cell in row:
                        if cell._tc in seen:
                            continue
                        seen.add(cell._tc)
                        coordinates = positions[cell._tc]
                        height = max(r for r, _ in coordinates) - min(r for r, _ in coordinates) + 1
                        width = max(c for _, c in coordinates) - min(c for _, c in coordinates) + 1
                        span = (f' rowspan="{height}"' if height > 1 else '') + (f' colspan="{width}"' if width > 1 else '')
                        output.add('<td' + span + '>')
                        blocks(cell, depth + 1)
                        output.add('</td>')
                    output.add('</tr>')
                output.add('</table>')
    blocks(doc)
    return dict(html=output.value(), pages=1)


def add_picture(output, data):
    from PIL import UnidentifiedImageError
    try:
        output.add(f'<img alt="原文内嵌图片" src="data:image/png;base64,{picture(BytesIO(data))}">')
    except (OSError, UnidentifiedImageError):
        output.add('<p>此内嵌图片格式暂不支持预览</p>')


def workbook(path, page):
    from spreadsheet import open_workbook
    from openpyxl.utils import get_column_letter
    warnings = []
    with open_workbook(path, lambda message: warnings.append(message) if message not in warnings else None) as sheets:
        require_page(page, len(sheets))
        view = sheets[page - 1]
        sheet = view.sheet
        rows = [row for row in range(1, min(sheet.max_row, 200) + 1) if view.visible(row, 1) or any(view.visible(row, column) for column in range(2, min(sheet.max_column, 40) + 1))]
        columns = [column for column in range(1, min(sheet.max_column, 40) + 1)
                   if any(view.visible(row, column) for row in rows)]
        merges, covered = {}, set()
        for merged in view.merges:
            visible_rows = [row for row in rows if merged.min_row <= row <= merged.max_row]
            visible_columns = [column for column in columns if merged.min_col <= column <= merged.max_col]
            if not visible_rows or not visible_columns:
                continue
            anchor = (visible_rows[0], visible_columns[0])
            value = view.cell(merged.min_row, merged.min_col) if view.visible(merged.min_row, merged.min_col) else ''
            merges[anchor] = (len(visible_rows), len(visible_columns), value)
            covered.update((row, column) for row in visible_rows for column in visible_columns if (row, column) != anchor)
        output = Markup()
        output.add('<p>' + escape(sheet.title) + '</p>')
        output.add('<table><thead><tr><th></th>' + ''.join(f'<th>{get_column_letter(column)}</th>' for column in columns) + '</tr></thead><tbody>')
        for row in rows:
            output.add(f'<tr><th>{row}</th>')
            for column in columns:
                if (row, column) in covered:
                    continue
                if (row, column) in merges:
                    rowspan, colspan, value = merges[(row, column)]
                    output.add(f'<td rowspan="{rowspan}" colspan="{colspan}">' + escape(value) + '</td>')
                else:
                    output.add('<td>' + escape(view.cell(row, column)) + '</td>')
            output.add('</tr>')
        output.add('</tbody></table>')
        for warning in warnings:
            output.add('<p>' + escape(warning) + '</p>')
        if sheet.max_row > 200 or sheet.max_column > 40:
            output.add('<p>在线预览展示前 200 行及前 40 列。</p>')
        return dict(html=output.value(), pages=len(sheets), title=sheet.title)


def slides(path, page):
    from pptx import Presentation
    from pptx.enum.shapes import MSO_SHAPE_TYPE

    deck = Presentation(path)
    require_page(page, len(deck.slides))
    width, height = deck.slide_width, deck.slide_height
    output = Markup()
    output.add(f'<div class="slide" style="aspect-ratio:{width}/{height}">')
    def shapes(items, width, height, origin_x=0, origin_y=0, depth=0):
        if depth > MAX_STRUCTURE_DEPTH:
            raise ParseFailure('CONTENT_LIMIT', '演示文稿组合层次过深，请拆分资料')
        for shape in items:
            group = shape.shape_type == MSO_SHAPE_TYPE.GROUP
            if not (group or shape.has_text_frame or shape.has_table or shape.shape_type == MSO_SHAPE_TYPE.PICTURE):
                continue
            if group and not len(shape.shapes):
                continue
            bounds = (
                f'left:{100 * (shape.left-origin_x) / width:.3f}%;top:{100 * (shape.top-origin_y) / height:.3f}%;'
                f'width:{100 * shape.width / width:.3f}%;height:{100 * shape.height / height:.3f}%'
            )
            output.add(f'<div class="shape" style="{bounds}">')
            if group:
                transform = shape._element.grpSpPr.xfrm
                if transform is None or transform.chExt is None or transform.chOff is None or transform.chExt.cx <= 0 or transform.chExt.cy <= 0:
                    raise ParseFailure('INVALID_DOCUMENT', '演示文稿组合坐标无效')
                shapes(shape.shapes, transform.chExt.cx, transform.chExt.cy, transform.chOff.x, transform.chOff.y, depth + 1)
            elif shape.has_table:
                output.add(table(shape.table.rows, lambda cell: escape(cell.text)))
            elif shape.shape_type == MSO_SHAPE_TYPE.PICTURE:
                add_picture(output, shape.image.blob)
            else:
                for line in shape.text_frame.paragraphs:
                    output.add('<p>' + escape(line.text) + '</p>')
            output.add('</div>')
    shapes(deck.slides[page - 1].shapes, width, height)
    output.add('</div>')
    return dict(html=output.value(), pages=len(deck.slides))


def preview_document(path, extension, page):
    if extension in {'png', 'jpg'}:
        require_page(page, 1)
        return dict(image=picture(path, 1150), pages=1)
    if extension == 'pdf':
        return pdf_page(path, page)
    check_office(path)
    return {'docx': word, 'xlsx': workbook, 'pptx': slides}[extension](path, page)
