from contextlib import closing
import json
import os
import sqlite3

from .scope import allowed
from .markets import now, parse_time


def data_file(name):
    directory = "/data" if os.path.isdir("/data") and os.access("/data", os.W_OK) else "."
    return os.path.join(os.getenv("MARKETEDGE_DATA_DIR", directory), name)


class Catalog:
    def connect(self):
        return closing(sqlite3.connect(data_file("marketedge-weekly.db"), timeout=15))

    def init(self):
        with self.connect() as db:
            db.executescript("""
                PRAGMA journal_mode=WAL;
                CREATE TABLE IF NOT EXISTS catalog (
                    ticker TEXT PRIMARY KEY, closes REAL NOT NULL, volume REAL NOT NULL,
                    category TEXT NOT NULL, search TEXT NOT NULL, generation TEXT NOT NULL,
                    payload TEXT NOT NULL
                );
                CREATE INDEX IF NOT EXISTS catalog_volume ON catalog(volume DESC, ticker);
                CREATE INDEX IF NOT EXISTS catalog_close ON catalog(closes);
                CREATE INDEX IF NOT EXISTS catalog_generation ON catalog(generation);
            """)

    def store(self, rows, generation):
        records = []
        for row in rows:
            closes = parse_time(row["close_time"])
            if closes and allowed(row):
                records.append((row["ticker"], closes.timestamp(), row["volume"], row["category"],
                                (row["title"] + " " + row["ticker"]).casefold(), generation, json.dumps(row)))
        with self.connect() as db, db:
            db.executemany("""
                INSERT INTO catalog VALUES (?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT(ticker) DO UPDATE SET closes=excluded.closes, volume=excluded.volume,
                    category=excluded.category, search=excluded.search, generation=excluded.generation,
                    payload=excluded.payload
            """, records)

    def finish(self, generation):
        while True:
            with self.connect() as db, db:
                deleted = db.execute("""DELETE FROM catalog WHERE rowid IN
                    (SELECT rowid FROM catalog WHERE generation <> ? LIMIT 5000)""", (generation,)).rowcount
            if deleted < 5000:
                return

    def get(self, ticker):
        with self.connect() as db:
            record = db.execute("SELECT payload FROM catalog WHERE ticker=?", (ticker,)).fetchone()
        return json.loads(record[0]) if record else None

    def page(self, query, category, limit, offset, days=7):
        present = now().timestamp()
        clauses = ["closes > ?", "closes <= ?"]
        values = [present, present + min(days, 7)*86400]
        if query:
            clauses.append("instr(search, ?) > 0")
            values.append(query.casefold())
        if category:
            clauses.append("category = ?")
            values.append(category)
        where = " AND ".join(clauses)
        with self.connect() as db:
            total = db.execute(f"SELECT count(*) FROM catalog WHERE {where}", values).fetchone()[0]
            rows = db.execute(f"""SELECT payload FROM catalog WHERE {where}
                               ORDER BY volume DESC, ticker LIMIT ? OFFSET ?""", [*values, limit, offset]).fetchall()
        return [json.loads(row[0]) for row in rows], total

    def summary(self, days=7):
        with self.connect() as db:
            groups = db.execute("SELECT category, count(*) FROM catalog WHERE closes > ? AND closes <= ? GROUP BY category",
                                (now().timestamp(), now().timestamp()+min(days, 7)*86400)).fetchall()
        return sum(count for _, count in groups), sorted(name for name, _ in groups if name)
