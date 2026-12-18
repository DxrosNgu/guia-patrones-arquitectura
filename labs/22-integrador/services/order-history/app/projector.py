"""El PROYECTOR: consume orders.events y actualiza la vista.

    python -m app.projector

Cada evento trae el traceparent de pedidos (lo puso su outbox): la actualización de la vista aparece en la
MISMA traza que la compra, como el último eslabón.
"""
import asyncio
import json
import logging
import signal

from aiokafka import AIOKafkaConsumer
from opentelemetry import propagate, trace
from opentelemetry.instrumentation.pymongo import PymongoInstrumentor
from opentelemetry.trace import SpanKind
from pymongo import MongoClient
from saga_kit.telemetry import setup_telemetry

from app.config import Settings
from app.projection import Projection

log = logging.getLogger("projector")
tracer = trace.get_tracer("order-history")


async def run(settings: Settings) -> None:
    projection = Projection(MongoClient(settings.mongo_url)[settings.mongo_db])
    consumer = AIOKafkaConsumer(*settings.topics.split(","), bootstrap_servers=settings.kafka_bootstrap_servers,
                                group_id=settings.group_id, enable_auto_commit=False, auto_offset_reset="earliest")
    await consumer.start()
    log.info("Proyector %s escuchando %s", settings.group_id, settings.topics)
    try:
        async for message in consumer:
            carrier = {k: v.decode() for k, v in (message.headers or []) if v is not None}
            with tracer.start_as_current_span(f"{message.topic} process", context=propagate.extract(carrier),
                                              kind=SpanKind.CONSUMER):
                try:
                    event = json.loads(message.value)
                except json.JSONDecodeError:
                    log.warning("Mensaje inválido en %s, se ignora", message.topic)
                else:
                    applied = await asyncio.to_thread(projection.apply, event)
                    log.info("%s %s %s", "✔" if applied else "↩ ya aplicado:", event.get("type"), event.get("aggregateId"))
            await consumer.commit()
    finally:
        await consumer.stop()


async def main(settings: Settings) -> None:
    # SIGTERM → cancelar → el finally cierra el consumidor y sale del consumer group (ver lab 14).
    asyncio.get_running_loop().add_signal_handler(signal.SIGTERM, asyncio.current_task().cancel)
    try:
        await run(settings)
    except asyncio.CancelledError:
        log.info("SIGTERM: proyector detenido; salió del consumer group")


if __name__ == "__main__":
    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)-5s [%(name)s] %(message)s")
    settings = Settings()
    if setup_telemetry(f"{settings.otel_service_name}-projector", settings.otel_exporter_otlp_endpoint):
        PymongoInstrumentor().instrument()
    asyncio.run(main(settings))
