FROM python:3.13-slim

ENV PYTHONDONTWRITEBYTECODE=1 \
    PYTHONUNBUFFERED=1 \
    PIP_NO_CACHE_DIR=1 \
    PIP_DISABLE_PIP_VERSION_CHECK=1 \
    SCRAPBOOK_DATA_DIR=/data

WORKDIR /app
COPY requirements.txt .
RUN pip install -r requirements.txt

COPY scrapbook ./scrapbook

# Non-root user with UID/GID 1000 (override with `user:` in compose if needed).
RUN groupadd --gid 1000 scrapbook \
 && useradd --uid 1000 --gid 1000 --no-create-home --home-dir /app --shell /usr/sbin/nologin scrapbook \
 && mkdir -p /data && chown 1000:1000 /data
USER 1000:1000

VOLUME ["/data"]
EXPOSE 8080

HEALTHCHECK --interval=30s --timeout=5s --start-period=10s \
  CMD ["python", "-c", "import urllib.request; urllib.request.urlopen('http://127.0.0.1:8080/api/v1/health', timeout=3)"]

# --proxy-headers: X-Forwarded-For is honoured only for requests coming from
# the addresses in FORWARDED_ALLOW_IPS (uvicorn's variable; default loopback
# only). Set it to the reverse proxy's address, never to "*" on a port that is
# reachable directly: clients could then pick their own IP and dodge the
# per-IP authentication limit.
CMD ["uvicorn", "scrapbook.main:app", "--host", "0.0.0.0", "--port", "8080", \
     "--proxy-headers", "--no-server-header"]
