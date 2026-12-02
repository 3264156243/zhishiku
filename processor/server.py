import asyncio
import importlib.util
import json
import os
from pathlib import Path
import secrets
import sys
import tempfile
import time
from fastapi import FastAPI, Header, HTTPException, Request
from fastapi.responses import JSONResponse

app = FastAPI(docs_url=None, redoc_url=None, openapi_url=None)
capacity = asyncio.Semaphore(1)
preview_capacity = asyncio.Semaphore(1)
formats = {'pdf', 'docx', 'xlsx', 'pptx', 'png', 'jpg'}


def authenticate(authorization):
    token_file = Path(os.environ.get('ZHIXU_PARSER_TOKEN_FILE', '../.local/processor.token'))
    expected = token_file.read_text(encoding='utf-8').strip()
    if not expected or not secrets.compare_digest(authorization or '', 'Bearer ' + expected):
        raise HTTPException(401, 'Unauthorized')


@app.get('/health')
async def health(authorization: str | None = Header(default=None)):
    authenticate(authorization)
    return dict(status='UP', formats=sorted(formats), ocrAvailable=importlib.util.find_spec('rapidocr_onnxruntime') is not None)


@app.post('/parse')
async def parse(request: Request, authorization: str | None = Header(default=None), x_document_format: str = Header(default='')):
    authenticate(authorization)
    return await process_document(request, x_document_format, capacity, 90)


@app.post('/preview')
async def preview(request: Request, page: int, authorization: str | None = Header(default=None), x_document_format: str = Header(default='')):
    authenticate(authorization)
    if not 1 <= page <= 2000:
        return JSONResponse(dict(code='PREVIEW_PAGE'), status_code=422)
    return await process_document(request, x_document_format, preview_capacity, 20, page)


async def process_document(request, x_document_format, slots, timeout, page=None):
    if x_document_format not in formats:
        return JSONResponse(dict(code='UNSUPPORTED_FORMAT', message='当前格式不支持解析'), status_code=422)
    async with slots:
        with tempfile.TemporaryDirectory(prefix='zhixu-parse-') as folder:
            source = Path(folder) / ('source.' + x_document_format)
            result_file = Path(folder) / 'result.json'
            size = 0
            with source.open('wb') as output:
                async for chunk in request.stream():
                    size += len(chunk)
                    if size > 100 * 1024 * 1024:
                        return JSONResponse(dict(code='FILE_LIMIT', message='原文件超出100MiB限制'), status_code=422)
                    output.write(chunk)
            options = [] if page is None else [str(page)]
            process = await asyncio.create_subprocess_exec(sys.executable, str(Path(__file__).with_name('parse_worker.py')),
                str(source), x_document_format, str(result_file), *options,
                stdout=asyncio.subprocess.DEVNULL, stderr=asyncio.subprocess.DEVNULL)
            started = time.monotonic()
            try:
                while process.returncode is None:
                    try:
                        await asyncio.wait_for(process.wait(), timeout=0.25)
                    except TimeoutError:
                        if await request.is_disconnected():
                            raise asyncio.CancelledError()
                        if time.monotonic() - started > timeout:
                            return JSONResponse(dict(code='PROCESSING_TIMEOUT'), status_code=422)
                if process.returncode != 0 or not result_file.exists():
                    return JSONResponse(dict(code='PROCESSING_FAILED', message='处理进程未完成，请检查文件后重试'), status_code=422)
                value = json.loads(result_file.read_text(encoding='utf-8'))
                return JSONResponse(value, status_code=200 if value.get('ok') else 422)
            finally:
                if process.returncode is None:
                    process.kill()
                    await process.wait()
