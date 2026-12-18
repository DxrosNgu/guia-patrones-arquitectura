"""Kit de mensajería para los participantes Python de la saga.

Reúne lo que ya construimos en labs anteriores para no repetirlo en cada servicio:
  - envelope.py : el formato común de los eventos
  - outbox.py   : Transactional Outbox + Polling Publisher (lab 15)
  - inbox.py    : Idempotent Consumer (lab 12)
  - consumer.py : consumidor de Kafka con DLQ y reintentos (lab 06)
  - telemetry.py: trazas, métricas y logs por OTLP (lab 10)

Lab 22: es OTRA versión del kit de shared/python. La traza viaja por la outbox (columna traceparent) y el
consumidor la continúa. Por eso vive aquí y no en shared/: los labs 16 y 17 no la necesitan.
"""
