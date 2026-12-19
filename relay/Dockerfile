FROM python:3.14-slim
WORKDIR /app
COPY requirements.txt .
RUN pip install --no-cache-dir -r requirements.txt && useradd --system --uid 10001 relay && mkdir /data && chown relay /data
COPY server.py .
USER relay
WORKDIR /data
EXPOSE 8787
ENV RELAY_BIND=0.0.0.0
CMD ["python", "/app/server.py"]
