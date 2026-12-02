"""Create an OCR PDF long enough to interrupt its real parser worker in the isolated test."""
from pathlib import Path
from pypdf import PdfReader, PdfWriter

root = Path(__file__).resolve().parents[1]
folder = root / '.local/parser-fixtures'
source = PdfReader(folder / '扫描.pdf')
document = PdfWriter()
for _ in range(16):
    document.add_page(source.pages[0])
with (folder / '修订中断.pdf').open('wb') as output:
    document.write(output)
print('Isolated revision interruption PDF prepared.')
