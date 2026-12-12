FROM python:3.12-slim
ENV PYTHONDONTWRITEBYTECODE=1 PYTHONUNBUFFERED=1
WORKDIR /app
COPY requirements.txt .
RUN pip install --no-cache-dir --only-binary ":all:" -r requirements.txt
COPY gateway/ ./gateway/
WORKDIR /app/gateway
USER 10001:10001
EXPOSE 8000
# 1 worker, 2 threads : mémoire minimale (nœuds à ~85 % de RAM).
CMD ["gunicorn", "aigw.wsgi:application", "--bind", "0.0.0.0:8000", "--workers", "1", "--threads", "2", "--timeout", "30", "--no-control-socket"]
