"""Inventario · lab 22 (integrador): el participante del lab 17, con telemetría."""

import asyncio
import contextlib
import logging

from aiokafka import AIOKafkaProducer
from fastapi import FastAPI
from pydantic import Field
from pydantic_settings import BaseSettings
from saga_kit.consumer import consume_forever
from saga_kit.outbox import relay_forever
from saga_kit.telemetry import setup_telemetry
from sqlalchemy import URL, create_engine, make_url, select

from app.db import init_schema
from app.saga import InventoryParticipant


class Settings(BaseSettings):
    database_url: str = Field(min_length=1)
    # En prod la contraseña llega APARTE, desde un archivo (DATABASE_PASSWORD_FILE → DATABASE_PASSWORD,
    # ver shared/docker/docker-entrypoint.sh) y reemplaza la de la URL: la URL deja de ser un secreto.
    database_password: str | None = None
    kafka_bootstrap_servers: str | None = None
    log_level: str = "INFO"
    otel_exporter_otlp_endpoint: str | None = None   # sin endpoint, sin telemetría (tests)


# Orquestación: inventario solo escucha los comandos que le manda el orquestador.
LISTENS_TO = ["inventory.commands"]   # orquestación: solo SUS comandos


def database_url(settings: Settings) -> URL:
    url = make_url(settings.database_url)
    return url.set(password=settings.database_password) if settings.database_password else url


def create_app(settings: Settings | None = None) -> FastAPI:
    settings = settings or Settings()
    logging.basicConfig(level=settings.log_level.upper(), format="%(levelname)s %(name)s: %(message)s")
    engine = create_engine(database_url(settings), pool_pre_ping=True)
    tables = init_schema(engine)
    participant = InventoryParticipant(engine, tables)

    @contextlib.asynccontextmanager
    async def lifespan(_app: FastAPI):
        tasks, producer = [], None
        if settings.kafka_bootstrap_servers:
            producer = AIOKafkaProducer(bootstrap_servers=settings.kafka_bootstrap_servers)
            await producer.start()
            tasks = [asyncio.create_task(relay_forever(engine, tables.outbox, producer)),
                     asyncio.create_task(consume_forever(settings.kafka_bootstrap_servers, "inventory", LISTENS_TO,
                                                         participant.handle, producer))]
        yield
        for task in tasks:
            task.cancel()
        with contextlib.suppress(asyncio.CancelledError):
            await asyncio.gather(*tasks)
        if producer:
            await producer.stop()

    app = FastAPI(title="Inventario (saga)", lifespan=lifespan)
    setup_telemetry("inventory", settings.otel_exporter_otlp_endpoint, app=app, engine=engine)

    @app.get("/api/stock")
    def list_stock():
        with engine.connect() as conn:
            rows = conn.execute(select(tables.stock).order_by(tables.stock.c.sku))
            return [{"sku": r.sku, "available": r.available} for r in rows]

    @app.get("/api/reservations")
    def list_reservations():
        with engine.connect() as conn:
            rows = conn.execute(select(tables.reservations).order_by(tables.reservations.c.id.desc()).limit(100))
            return [{"orderId": r.order_id, "sku": r.sku, "quantity": r.quantity, "status": r.status} for r in rows]

    @app.get("/health")
    def health():
        return {"status": "UP"}

    return app
