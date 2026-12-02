"""Generate real, disposable originals for every supported reader family."""
from pathlib import Path
import sys

root = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(root / "processor"))
from test_parsing import make_fixtures
from pypdf import PdfReader, PdfWriter
from openpyxl import load_workbook
from pptx import Presentation
from pptx.util import Inches
from PIL import Image

folder = root / ".local/reader-fixtures"
folder.mkdir(exist_ok=True)
make_fixtures(folder)
pdf = PdfReader(folder / "文字.pdf")
writer = PdfWriter()
writer.add_page(pdf.pages[0])
writer.add_page(pdf.pages[0])
with (folder / "两页手册.pdf").open("wb") as output:
    writer.write(output)
workbook = load_workbook(folder / "标准.xlsx")
sheet = workbook.create_sheet("第二个工作表")
sheet["A1"] = "第二表的费用说明"
workbook.save(folder / "标准.xlsx")
deck = Presentation(folder / "培训.pptx")
slide = deck.slides.add_slide(deck.slide_layouts[6])
slide.shapes.add_textbox(Inches(1), Inches(1), Inches(7), Inches(2)).text = "第二张幻灯片流程"
deck.save(folder / "培训.pptx")
Image.new("RGB", (320, 180), "#a8b9c4").save(folder / "不同照片.jpeg", quality=88)
print("Reader fixtures ready: real documents, two PDF pages, two visible sheets/slides, PNG/JPG/JPEG.")
