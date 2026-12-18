from dataclasses import dataclass

from saga_kit.tables import kit_tables
from sqlalchemy import (
    Column,
    DateTime,
    Engine,
    Integer,
    MetaData,
    String,
    Table,
    func,
    text,
)

# Stock inicial, pensado para provocar cada camino de la saga desde la tienda:
#   INV-002 sin stock → la saga termina REJECTED sin cobrar.
#   INV-003 (120,00): 9 unidades = 1080 > 1000 → la pasarela rechaza el cobro y se libera el stock.
#   INV-005 tiene UNA unidad: dos compras a la vez compiten por la última.
SEED = {"INV-001": 12, "INV-002": 0, "INV-003": 10, "INV-004": 30, "INV-005": 1, "INV-006": 8}


@dataclass
class Tables:
    stock: Table
    reservations: Table
    outbox: Table
    processed: Table


def init_schema(engine: Engine) -> Tables:
    metadata = MetaData()
    stock = Table("stock", metadata,
                  Column("sku", String(20), primary_key=True),
                  Column("available", Integer, nullable=False))
    reservations = Table("reservations", metadata,
                         Column("id", Integer, primary_key=True, autoincrement=True),
                         Column("order_id", String(64), nullable=False, index=True),
                         Column("sku", String(20), nullable=False),
                         Column("quantity", Integer, nullable=False),
                         Column("status", String(10), nullable=False),     # RESERVED | RELEASED
                         Column("created_at", DateTime(timezone=True), server_default=func.now()))
    outbox, processed = kit_tables(metadata)
    with engine.begin() as conn:
        metadata.create_all(conn)
        for sku, qty in SEED.items():
            conn.execute(text("INSERT INTO stock VALUES (:s, :q) ON CONFLICT (sku) DO NOTHING"), {"s": sku, "q": qty})
    return Tables(stock, reservations, outbox, processed)
