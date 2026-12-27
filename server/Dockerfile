FROM python:3.12-slim
WORKDIR /app
COPY schoolflow_server.py skullflow_server.py admin_promos.py ./
COPY sf_backend/*.py ./sf_backend/
VOLUME ["/var/lib/schoolflow"]
ENV SCHOOLFLOW_HOST=0.0.0.0
ENV SCHOOLFLOW_PORT=8787
ENV SCHOOLFLOW_DB_PATH=/var/lib/schoolflow/schoolflow.db
EXPOSE 8787
CMD ["python3", "schoolflow_server.py"]
