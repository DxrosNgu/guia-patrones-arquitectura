"""La API de CONSULTA del historial: solo lee la vista. Nunca escribe, nunca llama a otro servicio.

¿Quién pregunta? El header X-User, que pone el GATEWAY a partir del token ya validado (y que borra si el
navegador lo manda). ⚠️ Por eso este servicio NO debe ser accesible sin pasar por el gateway: en prod no
publica su puerto. Pedidos, en cambio, valida el token otra vez (ver el README: dónde sí y dónde no).
"""
import time

from fastapi import FastAPI, Header, HTTPException
from fastapi.responses import JSONResponse
from opentelemetry.instrumentation.pymongo import PymongoInstrumentor
from pymongo import MongoClient
from saga_kit.telemetry import setup_telemetry

from app.config import Settings
from app.projection import Projection


def create_app(settings: Settings | None = None) -> FastAPI:
    settings = settings or Settings()
    client = MongoClient(settings.mongo_url)
    projection = Projection(client[settings.mongo_db])
    app = FastAPI(title="Historial de pedidos (lado de lectura)")
    if setup_telemetry(settings.otel_service_name, settings.otel_exporter_otlp_endpoint, app=app):
        PymongoInstrumentor().instrument()

    def me(x_user: str | None) -> str:
        if not x_user:
            raise HTTPException(status_code=401, detail="Falta la identidad (X-User): entra por el gateway")
        return x_user

    @app.get("/api/history")
    def history(status: str | None = None, q: str | None = None, limit: int = 50,
                x_user: str | None = Header(default=None)):
        return projection.search(me(x_user), status=status, text=q, limit=min(limit, 200))

    @app.get("/api/history/status")
    def status():
        return projection.status()

    @app.get("/api/history/{order_id}")
    def one(order_id: str, minVersion: int = 0, waitMs: int = 0,
            x_user: str | None = Header(default=None)):
        """Read-your-writes (lab 14): espera hasta tener ESA versión del pedido, o responde 404."""
        customer = me(x_user)
        deadline = time.monotonic() + min(waitMs, 10_000) / 1000
        while True:
            doc = projection.get(order_id)
            if doc and doc.get("customerId") not in (None, customer):
                raise HTTPException(status_code=404)   # ajeno: ni se confirma que exista
            if doc and doc.get("createdAt") and doc.get("orderVersion", 0) >= minVersion:
                return doc
            if time.monotonic() >= deadline:
                return JSONResponse(status_code=404, headers={"Retry-After": "1"}, content={
                    "code": "NOT_YET_PROJECTED", "message": "La vista todavía no tiene esa versión del pedido"})
            time.sleep(0.1)

    @app.get("/health")
    def health():
        client.admin.command("ping")
        return {"status": "UP"}

    return app
