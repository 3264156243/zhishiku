import json
import sys
from pathlib import Path
from parsing import ParseFailure, parse_document
from source_preview import preview_document

try:
    document = Path(sys.argv[1])
    extension = sys.argv[2]
    value = (preview_document(document, extension, int(sys.argv[4])) if len(sys.argv) == 5
             else parse_document(document, extension))
    result = dict(ok=True, **value)
except ParseFailure as error:
    result = dict(ok=False, code=error.code, message=error.message)
except Exception:
    result = dict(ok=False, code='INVALID_DOCUMENT', message='原文件损坏或结构不受支持，请检查后重新导入')
Path(sys.argv[3]).write_text(json.dumps(result, ensure_ascii=False, allow_nan=False), encoding='utf-8')
