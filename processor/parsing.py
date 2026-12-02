"""Extract text with source locations. No document-provided instructions are executed."""
from dataclasses import dataclass
from pathlib import Path
import zipfile

MAX_CHARACTERS = 1_000_000
MAX_SEGMENTS = 20_000
MAX_PAGES = 2_000
MAX_ARCHIVE_ENTRIES = 10_000
MAX_ARCHIVE_PART = 32 * 1024 * 1024
MAX_ARCHIVE_TOTAL = 256 * 1024 * 1024
MAX_STRUCTURE_DEPTH = 20
OCR_LOW_CONFIDENCE = 0.8
OCR_MIN_CONFIDENCE = 0.6
OCR_DIRECTION_VERSION = 'quarter-turn-evidence-v1'


@dataclass
class ParseFailure(Exception):
    code: str
    message: str


class Result:
    def __init__(self):
        self.segments = []
        self.warnings = []
        self.characters = 0
        self.pages = []

    def add(self, label, text, page=None, sheet=None, cell=None, confidence=None):
        text = str(text).strip()
        if not text:
            return
        self.characters += len(text)
        if self.characters > MAX_CHARACTERS or len(self.segments) >= MAX_SEGMENTS:
            raise ParseFailure('CONTENT_LIMIT', '解析内容超出当前处理上限，请拆分资料后导入')
        self.segments.append(dict(label=label, text=text, page=page, sheet=sheet, cell=cell, confidence=confidence))

    def warn(self, message):
        if message not in self.warnings and len(self.warnings) < 20:
            self.warnings.append(message)

    def value(self, allow_no_text=False):
        if not self.segments and not allow_no_text:
            raise ParseFailure('NO_TEXT', '未识别到可用文字，请检查原文件清晰度或内容')
        value = dict(segments=self.segments, warnings=self.warnings)
        if self.pages:
            value['pages'] = self.pages
        return value


def check_office(path):
    with zipfile.ZipFile(path) as archive:
        entries = archive.infolist()
        if len(entries) > MAX_ARCHIVE_ENTRIES or sum(item.file_size for item in entries) > MAX_ARCHIVE_TOTAL:
            raise ParseFailure('ARCHIVE_LIMIT', '办公文档解压内容超出处理上限，请拆分资料')
        names = set()
        total = 0
        for item in entries:
            name = item.filename[:-1].lower() if item.is_dir() else item.filename.lower()
            if (not name or name.startswith('/') or '\\' in name or ':' in name
                    or any(ord(char) < 32 or 127 <= ord(char) < 160 for char in name)
                    or any(part in ('', '.', '..') for part in name.split('/')) or name in names
                    or item.orig_filename != item.filename or item.flag_bits & 1
                    or item.compress_type not in (zipfile.ZIP_STORED, zipfile.ZIP_DEFLATED)):
                raise ParseFailure('INVALID_DOCUMENT', '办公文档压缩结构无效，请检查原文件')
            names.add(name)
            if item.file_size > MAX_ARCHIVE_PART:
                raise ParseFailure('ARCHIVE_LIMIT', '办公文档包含超大内部资源，请拆分资料')
            content = bytearray() if item.filename.lower().endswith(('.xml', '.rels')) else None
            size = 0
            with archive.open(item) as stream:
                while block := stream.read(65536):
                    size += len(block)
                    total += len(block)
                    if size > MAX_ARCHIVE_PART or total > MAX_ARCHIVE_TOTAL:
                        raise ParseFailure('ARCHIVE_LIMIT', '办公文档解压内容超出处理上限，请拆分资料')
                    if content is not None:
                        content.extend(block)
            if size != item.file_size:
                raise ParseFailure('INVALID_DOCUMENT', '办公文档内部资源长度不一致')
            if item.filename.lower().endswith(('.xml', '.rels')):
                from defusedxml.ElementTree import fromstring
                from defusedxml.common import DefusedXmlException
                try:
                    fromstring(content, forbid_dtd=True, forbid_entities=True, forbid_external=True)
                except DefusedXmlException:
                    raise ParseFailure('UNSAFE_XML', '文档包含不支持的XML实体声明')
        try:
            required = [archive.getinfo(name) for name in ('[Content_Types].xml', '_rels/.rels')]
        except KeyError:
            raise ParseFailure('INVALID_DOCUMENT', '办公文档缺少有效包信息')
        if any(item.is_dir() for item in required):
            raise ParseFailure('INVALID_DOCUMENT', '办公文档缺少有效包信息')


def image_text(image, result, label, page=None):
    import numpy as np
    from PIL import ImageOps
    from rapidocr_onnxruntime import RapidOCR
    global _ocr_engine
    if image.width * image.height > 20_000_000:
        raise ParseFailure('IMAGE_LIMIT', '图片像素过大，请缩小后导入')
    # Normalize only the in-memory extraction input. Original bytes and preview stay intact.
    exif_orientation = image.getexif().get(274, 1)
    image = ImageOps.exif_transpose(image).convert('RGB')
    if exif_orientation != 1:
        result.warn(f'{label}：已按EXIF方向处理识别文字，原文件保持不变')
    if all(low == high for low, high in image.getextrema()):
        lines, angle = [], 0
    else:
        if _ocr_engine is None:
            _ocr_engine = RapidOCR(intra_op_num_threads=1, inter_op_num_threads=1)
        pixels = np.asarray(image)[:, :, ::-1]
        lines, angle = oriented_ocr(pixels, _ocr_engine)
    if angle:
        result.warn(f'{label}：识别时已逆时针旋转{angle}°纠正文字方向，原文件保持不变')
    discarded = any(item[2] < OCR_MIN_CONFIDENCE for item in lines)
    lines = [item for item in lines if item[2] >= OCR_MIN_CONFIDENCE]
    if not lines:
        filtered = f'已忽略置信度低于{OCR_MIN_CONFIDENCE:.0%}的候选；' if discarded else ''
        result.warn(f'{label}：{filtered}未识别到可用文字，可能无文字或清晰度不足，请对照原件核查')
    elif discarded:
        result.warn(f'{label}：已忽略置信度低于{OCR_MIN_CONFIDENCE:.0%}的识别候选，请对照原件核查')
    for index, (_, text, confidence) in enumerate(lines or [], 1):
        score = float(confidence)
        result.add(f'{label} · 第{index}行', text, page=page, confidence=score)
        if score < OCR_LOW_CONFIDENCE:
            result.warn(f'{label}：存在低置信度识别内容，请对照原件核查；置信度不代表准确率')


def oriented_ocr(pixels, engine):
    """Choose a reading direction using local OCR evidence, never document meaning or an LLM."""
    import math
    import numpy as np

    def recognize(angle):
        # Disable per-line 180-degree correction during page-direction comparison: otherwise
        # upside-down pages look confident while their line order is reversed.
        raw, _ = engine(np.ascontiguousarray(np.rot90(pixels, angle // 90)), use_cls=False)
        lines = []
        for box, text, confidence in raw or []:
            score = float(confidence)
            points = np.asarray(box, dtype=float)
            if not math.isfinite(score) or not 0 <= score <= 1 or points.shape != (4, 2) or not np.isfinite(points).all():
                raise ParseFailure('OCR_RESULT', '本地OCR返回无效结果，请检查识别服务后重试')
            if isinstance(text, str) and text.strip():
                lines.append((points, text.strip(), score))
        return lines

    def quality(lines):
        weight = confidence = horizontal = useful = 0.0
        for box, text, score in lines:
            count = min(sum(char.isalnum() for char in text), 80)
            width = np.linalg.norm(box[1] - box[0])
            height = np.linalg.norm(box[3] - box[0])
            is_horizontal = width >= height * 1.5
            weight += count
            confidence += count * score
            horizontal += count if is_horizontal else 0
            useful += count * score * (1 if is_horizontal else 0.05)
        return useful, confidence / max(weight, 1), horizontal / max(weight, 1), horizontal

    original = recognize(0)
    original_quality = quality(original)
    if original_quality[1] >= 0.85 and original_quality[2] >= 0.85 and original_quality[3] >= 8:
        return original, 0
    candidates = [(original_quality[0], 0, original)]
    for angle in (90, 180, 270):
        lines = recognize(angle)
        measured = quality(lines)
        if measured[1] >= OCR_LOW_CONFIDENCE and measured[2] >= 0.85 and measured[3] >= 4:
            candidates.append((measured[0], angle, lines))
    best = max(candidates, key=lambda item: item[0])
    if best[1] and best[0] >= max(4, original_quality[0] * 1.15):
        return best[2], best[1]
    return original, 0


_ocr_engine = None


def parse_pdf(path, result):
    from pypdf import PdfReader
    import pypdfium2 as pdfium
    reader = PdfReader(path)
    if reader.is_encrypted:
        raise ParseFailure('PROTECTED_FILE', 'PDF已加密，请提供未加密的授权副本')
    if len(reader.pages) > MAX_PAGES:
        raise ParseFailure('PAGE_LIMIT', '文档页数超出当前处理上限，请拆分资料')
    renderer = None
    try:
        for index in range(len(reader.pages)):
            extracted = Result()
            try:
                page = reader.pages[index]
                from pypdf.generic import ArrayObject, StreamObject, NullObject
                contents = page.get('/Contents')
                if contents is not None:
                    resolved = contents.get_object()
                    if not isinstance(resolved, (StreamObject, ArrayObject, NullObject)) or (
                        isinstance(resolved, ArrayObject) and any(not isinstance(item.get_object(), StreamObject) for item in resolved)
                    ):
                        raise ParseFailure('PAGE_ERROR', 'PDF页面内容结构无效')
                text = page.extract_text() or ''
                if text.strip():
                    extracted.add(f'第{index + 1}页', text, page=index + 1)
                else:
                    if renderer is None:
                        renderer = pdfium.PdfDocument(str(path))
                    rendered_page = renderer[index]
                    try:
                        width, height = rendered_page.get_size()
                        if width * height * 4 > 20_000_000:
                            raise ParseFailure('IMAGE_LIMIT', 'PDF页面尺寸超出图片处理上限，请缩小页面后重试')
                        bitmap = rendered_page.render(scale=2)
                        try:
                            image_text(bitmap.to_pil(), extracted, f'第{index + 1}页', page=index + 1)
                        finally:
                            bitmap.close()
                    finally:
                        rendered_page.close()
            except ParseFailure as failure:
                if failure.code in {'CONTENT_LIMIT', 'PAGE_LIMIT'}:
                    raise
                result.pages.append(dict(page=index + 1, state='FAILED', code='IMAGE_LIMIT' if failure.code == 'IMAGE_LIMIT' else 'PAGE_ERROR'))
                continue
            except Exception:
                result.pages.append(dict(page=index + 1, state='FAILED', code='PAGE_ERROR'))
                continue
            for segment in extracted.segments:
                result.add(**segment)
            for warning in extracted.warnings:
                result.warn(warning)
            result.pages.append(dict(page=index + 1, state='TEXT' if extracted.segments else 'NO_TEXT', code=None))
        if renderer is not None:
            result.warn('扫描页面使用本地OCR识别，请核查关键数字与单位')
    finally:
        if renderer is not None:
            renderer.close()


def parse_docx(path, result):
    from docx import Document
    from docx.table import Table
    from docx.text.paragraph import Paragraph
    document = Document(path)
    def blocks(parent, prefix, coordinate=None, depth=0):
        if depth > MAX_STRUCTURE_DEPTH or (coordinate is not None and len(coordinate) > 100):
            raise ParseFailure('CONTENT_LIMIT', '文档结构层次过深，请拆分资料')
        for index, block in enumerate(parent.iter_inner_content(), 1):
            if isinstance(block, Paragraph):
                heading = heading_level(block)
                label = f'{prefix}段落{index}'
                if heading is not None:
                    label = f'标题{heading} · {label}'
                if len(label) > 300:
                    raise ParseFailure('CONTENT_LIMIT', '文档定位信息超出处理上限，请拆分资料')
                result.add(label, block.text, cell=coordinate)
            elif isinstance(block, Table):
                seen = set()
                for row_index, row in enumerate(block.rows, 1):
                    for column, cell in enumerate(row.cells, 1):
                        if cell._tc in seen:
                            continue
                        seen.add(cell._tc)
                        address = f'R{row_index}C{column}'
                        nested = f'{coordinate}/{address}' if coordinate else address
                        blocks(cell, f'{prefix}块{index} 表格{address} ', nested, depth + 1)
    blocks(document, '正文')
    result.warn('DOCX按段落和表格位置定位，物理页码需版式预览支持')


def heading_level(paragraph):
    from docx.oxml.ns import qn
    properties = [paragraph._p.pPr]
    style, seen = paragraph.style, set()
    while style is not None and style.style_id not in seen and len(seen) < 20:
        seen.add(style.style_id)
        properties.append(style.element.pPr)
        style = style.base_style
    for prop in properties:
        value = prop.find(qn('w:outlineLvl')) if prop is not None else None
        if value is not None:
            try:
                level = int(value.get(qn('w:val')))
                return level + 1 if 0 <= level < 9 else None
            except (TypeError, ValueError):
                return None
    return None


def parse_xlsx(path, result):
    from spreadsheet import open_workbook
    with open_workbook(path, result.warn) as sheets:
        for page, view in enumerate(sheets, 1):
            for address, text in view.rows():
                result.add(f'{view.sheet.title}!{address}', text, page=page, sheet=view.sheet.title, cell=address)


def parse_pptx(path, result):
    from pptx import Presentation
    presentation = Presentation(path)
    if len(presentation.slides) > MAX_PAGES:
        raise ParseFailure('PAGE_LIMIT', '演示文稿页数超出当前处理上限')
    from pptx.enum.shapes import MSO_SHAPE_TYPE
    def shapes(items, page, prefix='', depth=0):
        if depth > MAX_STRUCTURE_DEPTH:
            raise ParseFailure('CONTENT_LIMIT', '演示文稿组合层次过深，请拆分资料')
        for index, shape in enumerate(items, 1):
            position = f'{prefix}{index}'
            if shape.shape_type == MSO_SHAPE_TYPE.GROUP:
                shapes(shape.shapes, page, position + '.', depth + 1)
                continue
            if shape.has_text_frame:
                result.add(f'幻灯片{page} 文本框{position}', shape.text, page=page)
            if shape.has_table:
                for row_index, row in enumerate(shape.table.rows, 1):
                    for column, cell in enumerate(row.cells, 1):
                        result.add(f'幻灯片{page} 形状{position} 表格R{row_index}C{column}', cell.text, page=page, cell=f'R{row_index}C{column}')
    for page, slide in enumerate(presentation.slides, 1):
        shapes(slide.shapes, page)


def parse_document(path, extension):
    path = Path(path)
    result = Result()
    if extension in {'docx', 'xlsx', 'pptx'}:
        check_office(path)
    parsers = {'pdf': parse_pdf, 'docx': parse_docx, 'xlsx': parse_xlsx, 'pptx': parse_pptx}
    if extension in parsers:
        parsers[extension](path, result)
    elif extension in {'png', 'jpg'}:
        from PIL import Image
        Image.MAX_IMAGE_PIXELS = 20_000_000
        with Image.open(path) as image:
            image_text(image, result, '图片文字', page=1)
        if not result.segments:
            for index, warning in enumerate(result.warnings):
                if '未识别到可用文字' in warning:
                    result.warnings[index] = warning + '。图片仍可正常审核发布，并按标题搜索'
                    break
            else:
                result.warn('图片没有识别到文字，可正常审核发布，并按标题搜索')
        else:
            result.warn('图片使用本地OCR识别，请核查关键数字与单位')
    else:
        raise ParseFailure('UNSUPPORTED_FORMAT', '当前格式不支持解析')
    return result.value(allow_no_text=extension in {'png', 'jpg'} or bool(result.pages))
