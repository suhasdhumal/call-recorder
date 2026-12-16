# Official Docker library image via AWS ECR Public (no Docker Hub pull limits/outages on CI or the VM).
FROM public.ecr.aws/docker/library/python:3.12-slim-bookworm
ENV PYTHONDONTWRITEBYTECODE=1 PYTHONUNBUFFERED=1 PIP_DISABLE_PIP_VERSION_CHECK=1 PIP_NO_CACHE_DIR=1 DATA_DIR=/data
WORKDIR /srv
RUN apt-get update && apt-get upgrade -y && rm -rf /var/lib/apt/lists/*
COPY requirements.txt .
RUN pip install -r requirements.txt \
    && useradd -u 10002 -m -s /usr/sbin/nologin recorder \
    && mkdir /data && chown recorder:recorder /data && chmod 700 /data
COPY --chown=root:root app ./app
USER 10002:10002
EXPOSE 8001
HEALTHCHECK --interval=60s --timeout=5s --start-period=20s CMD python -c "import urllib.request;urllib.request.urlopen('http://127.0.0.1:8001/healthz')"
CMD ["uvicorn", "app.main:app", "--host", "0.0.0.0", "--port", "8001", "--proxy-headers", "--forwarded-allow-ips", "*", \
     "--no-server-header", "--timeout-keep-alive", "5", "--limit-concurrency", "50"]
