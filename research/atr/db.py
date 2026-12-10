"""Connection to autotrade-postgres from the research container (docker network autotrade_default).
Research writes only to the ref.* backfill tables and research.* tables of V84 (first V81); it reads md.*, hist.*, ref.*."""
import os

import psycopg


def connect(autocommit=False):
    dsn = os.environ.get('RESEARCH_PG_DSN', 'host=postgres port=5432 dbname=autotrade user=autotrade password='
                         + os.environ.get('PGPASSWORD', 'autotrade'))
    conn = psycopg.connect(dsn, autocommit=autocommit)
    with conn.cursor() as cur:
        cur.execute("set time zone 'Asia/Kolkata'")
        cur.execute("set statement_timeout = '15min'")
    return conn
