from decimal import Decimal
import os

from sqlalchemy import JSON, Column, Integer, String, create_engine, select, update
from sqlalchemy.orm import DeclarativeBase, Session

from .markets import DEMO, now


class Base(DeclarativeBase):
    pass


class Account(Base):
    __tablename__ = "account"
    id = Column(Integer, primary_key=True)
    bankroll = Column(Integer, nullable=False)
    cash = Column(Integer, nullable=False)
    settings = Column(JSON, nullable=False)


class Entry(Base):
    __tablename__ = "entries"
    id = Column(Integer, primary_key=True)
    request_id = Column(String(64), nullable=False, unique=True)
    ticker = Column(String(150), nullable=False)
    side = Column(String(3), nullable=False)
    data = Column(JSON, nullable=False)
    outcome = Column(String(12))
    payout = Column(Integer)
    settled_at = Column(String(40))


class Watch(Base):
    __tablename__ = "watchlist"
    ticker = Column(String(150), primary_key=True)


def units(value):
    return int(round(Decimal(str(value)) * 10000))


class Ledger:
    def __init__(self, url=None):
        self.engine = create_engine(url or os.getenv("DATABASE_URL", "sqlite:///marketedge-demo.db" if DEMO else "sqlite:///marketedge.db"))

    def init(self, defaults):
        Base.metadata.create_all(self.engine)
        with Session(self.engine) as db, db.begin():
            if not db.get(Account, 1):
                starting = units(os.getenv("PAPER_BANKROLL", "1000"))
                if starting <= 0:
                    raise ValueError("PAPER_BANKROLL must be positive")
                db.add(Account(id=1, bankroll=starting, cash=starting, settings=defaults))

    def settings(self, replace=None):
        with Session(self.engine) as db, db.begin():
            account = db.get(Account, 1)
            if replace is not None:
                db.execute(update(Account).where(Account.id == 1).values(settings=replace))
            value = dict(account.settings)
            value.setdefault("budget", 20)
            value["preferred_days"] = min(7, value.get("preferred_days", 7))
            return value

    def watch(self, ticker=None, enabled=False):
        with Session(self.engine) as db, db.begin():
            if ticker:
                if enabled:
                    db.merge(Watch(ticker=ticker))
                    db.flush()
                else:
                    existing = db.get(Watch, ticker)
                    if existing:
                        db.delete(existing)
                        db.flush()
            return list(db.scalars(select(Watch.ticker).order_by(Watch.ticker)))

    def existing(self, request_id):
        with Session(self.engine) as db:
            return db.scalar(select(Entry.id).where(Entry.request_id == request_id))

    def enter(self, request_id, ticker, side, data):
        with Session(self.engine) as db, db.begin():
            amount = units(data["cost"])
            debit = db.execute(update(Account).where(Account.id == 1, Account.cash >= amount)
                               .values(cash=Account.cash - amount))
            existing = db.scalar(select(Entry.id).where(Entry.request_id == request_id))
            if existing is not None:
                if debit.rowcount:
                    db.execute(update(Account).where(Account.id == 1).values(cash=Account.cash + amount))
                return existing
            if debit.rowcount != 1:
                raise ValueError("Insufficient paper cash")
            row = Entry(request_id=request_id, ticker=ticker, side=side, data=data)
            db.add(row)
            db.flush()
            return row.id

    def settle(self, market):
        outcome = market["result"]
        if market["status"] not in ("finalized", "settled") or outcome not in ("yes", "no", "void", "scalar"):
            return
        value = market["settlement_value"]
        if outcome == "scalar" and value is None:
            return
        with Session(self.engine) as db, db.begin():
            for row in db.scalars(select(Entry).where(Entry.ticker == market["ticker"], Entry.outcome.is_(None))):
                if outcome == "void":
                    payout = units(row.data["premium"])
                elif outcome == "scalar":
                    yes_units = units(value)
                    payout = row.data["quantity"] * (yes_units if row.side == "yes" else 10000 - yes_units)
                else:
                    payout = units(row.data["quantity"] if row.side == outcome else 0)
                changed = db.execute(update(Entry).where(Entry.id == row.id, Entry.outcome.is_(None))
                                     .values(outcome=outcome, payout=payout, settled_at=now().isoformat()))
                if changed.rowcount:
                    db.execute(update(Account).where(Account.id == 1).values(cash=Account.cash + payout))

    def portfolio(self):
        with Session(self.engine) as db:
            account = db.get(Account, 1)
            rows = list(db.scalars(select(Entry).order_by(Entry.id)))
            return {"bankroll": account.bankroll / 10000, "cash": account.cash / 10000,
                    "entries": [row.data | {"id": row.id, "ticker": row.ticker, "side": row.side,
                                "outcome": row.outcome, "settled_at": row.settled_at,
                                "payout": row.payout / 10000 if row.payout is not None else None}
                                for row in rows]}
