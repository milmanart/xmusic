# xMusic Connect broker: ~20 MB RSS, no audio, state in /data (JSON).
FROM python:3.12-alpine
RUN pip install --no-cache-dir "websockets==17.4" && adduser -D -H -u 10001 xc
WORKDIR /app
COPY connect_server /app/connect_server
ENV PYTHONDONTWRITEBYTECODE=1 PYTHONUNBUFFERED=1 \
    XC_HOST=127.0.0.1 XC_PORT=8095 XC_DATA=/data XC_TRUST_PROXY=1
USER 10001:10001
CMD ["python", "-m", "connect_server"]
