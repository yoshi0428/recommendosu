FROM python:3.15-slim

ENV PYTHONDONTWRITEBYTECODE=1
ENV PYTHONUNBUFFERED=1

# One malloc arena for every thread. Requests run in asyncio.to_thread worker
# threads, and glibc's per-thread arenas hand the recommender's large numpy
# temporaries back to the OS and inflate peak RSS. See PERFORMANCE.md.
ENV MALLOC_ARENA_MAX=1

# Single-threaded OpenBLAS avoids thread-pool wake/sync overhead on the small
# batched distance GEMMs in content_similarity (~30% faster typical requests)
# and prevents thread oversubscription across concurrent worker threads.
ENV OPENBLAS_NUM_THREADS=1

# DEBUG also logs the recommendation config and each request's top 10.
ENV LOG_LEVEL=INFO

WORKDIR /app

COPY requirements.txt .
RUN pip install --no-cache-dir -r requirements.txt

COPY . .

EXPOSE 8000

CMD ["python", "-m", "uvicorn", "main:app", "--host", "0.0.0.0", "--port", "8000"]
