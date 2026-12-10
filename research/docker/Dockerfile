# autotrade-research:2 (10 Dec 2026): the research harness image (R1-R3). Python 3.12 with pinned numeric packages.
# :1 (DuckDB only) stays for the nightly research Parquet cache. Build: docker build -t autotrade-research:2 research/docker
FROM python:3.12-slim
RUN pip install --no-cache-dir \
      numpy==2.1.3 pandas==2.2.3 scipy==1.14.1 statsmodels==0.14.4 \
      duckdb==1.1.3 "psycopg[binary]==3.2.3" pyarrow==18.1.0 PyYAML==6.0.2 pytest==8.3.4 \
 && python -c "import duckdb; c=duckdb.connect(); c.execute('INSTALL postgres'); c.execute('LOAD postgres')"
ENV PYTHONDONTWRITEBYTECODE=1 PYTHONUNBUFFERED=1 TZ=Asia/Kolkata
WORKDIR /work
