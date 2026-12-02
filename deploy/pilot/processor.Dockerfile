ARG PYTHON_IMAGE=python:3.12-slim
FROM ${PYTHON_IMAGE}
WORKDIR /app
COPY requirements.lock.txt ./
RUN sed 's/^opencv-python==/opencv-python-headless==/' requirements.lock.txt > /tmp/requirements-linux.txt \
    && python -m pip install --no-cache-dir --only-binary=:all: --no-deps -r /tmp/requirements-linux.txt \
    && rm /tmp/requirements-linux.txt \
    && python -c 'import cv2, lxml, numpy, onnxruntime, PIL, rapidocr_onnxruntime, pypdfium2, fastapi, uvicorn'
COPY server.py parsing.py parse_worker.py source_preview.py spreadsheet.py ./
RUN python -c 'import server, parsing, source_preview, spreadsheet, defusedxml'
CMD ["python", "-m", "uvicorn", "server:app", "--host", "0.0.0.0", "--port", "8088", "--no-access-log"]
