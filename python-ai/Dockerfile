# Pinned Python 3.10 runtime to guarantee UMAP/Numba pickle bytecode compatibility (ADR-0001)
FROM python:3.10-slim

WORKDIR /app

ENV PYTHONDONTWRITEBYTECODE=1 \
    PYTHONUNBUFFERED=1

COPY requirements.txt .
RUN pip install --no-cache-dir -r requirements.txt

COPY app ./app
COPY scripts ./scripts

# Build-time runtime verification: confirm Python 3.10 + UMAP/FlavorEmbedder + FastAPI app import cleanly
RUN python -c "import sys; assert sys.version_info[:2] == (3, 10), sys.version; import umap, sklearn, numpy; from app.embedder import FlavorEmbedder; from app.main import app; print('python-ai ready:', app.title)"

EXPOSE 8081
CMD ["uvicorn", "app.main:app", "--host", "0.0.0.0", "--port", "8081"]
