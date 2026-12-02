"""Small source files with real page, paragraph and cell positions for isolated tests."""
from pathlib import Path
from docx import Document
from openpyxl import Workbook

folder = Path(__file__).resolve().parents[1] / '.local/citation-fixtures'
folder.mkdir(exist_ok=True)
document = Document()
document.add_paragraph('企业差旅管理办法')
document.add_paragraph('差旅住宿上限500元，需部门审批。')
table = document.add_table(rows=1, cols=2)
table.cell(0, 0).text = '交通'
table.cell(0, 1).text = '高铁二等座'
document.save(folder / '差旅办法.docx')
book = Workbook()
sheet = book.active
sheet.title = '销售表'
sheet.append(['项目', '额度'])
sheet.append(['月度', '销售限额500'])
book.save(folder / '销售表.xlsx')

objects = [b'<< /Type /Catalog /Pages 2 0 R >>', b'<< /Type /Pages /Kids [3 0 R 5 0 R 7 0 R] /Count 3 >>']
for message in [b'Introduction', b'Contents', b'Travel policy amount 500']:
    stream_id = len(objects) + 2
    objects.append(b'<< /Type /Page /Parent 2 0 R /MediaBox [0 0 500 200] /Resources << /Font << /F1 9 0 R >> >> /Contents ' + str(stream_id).encode() + b' 0 R >>')
    content = b'BT /F1 20 Tf 40 100 Td (' + message + b') Tj ET'
    objects.append(b'<< /Length ' + str(len(content)).encode() + b' >>\nstream\n' + content + b'\nendstream')
objects.append(b'<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>')
pdf = bytearray(b'%PDF-1.4\n')
offsets = [0]
for number, value in enumerate(objects, 1):
    offsets.append(len(pdf))
    pdf.extend(str(number).encode() + b' 0 obj\n' + value + b'\nendobj\n')
xref = len(pdf)
pdf.extend(f'xref\n0 {len(objects) + 1}\n0000000000 65535 f \n'.encode())
for offset in offsets[1:]:
    pdf.extend(f'{offset:010d} 00000 n \n'.encode())
pdf.extend(f'trailer\n<< /Size {len(objects) + 1} /Root 1 0 R >>\nstartxref\n{xref}\n%%EOF'.encode())
(folder / '三页制度.pdf').write_bytes(pdf)
print('Citation PDF, DOCX and XLSX fixtures prepared.')
