from pydantic_settings import BaseSettings


class Settings(BaseSettings):
    mongo_url: str = "mongodb://localhost:27017"
    mongo_db: str = "order_history"
    kafka_bootstrap_servers: str = "localhost:9092"
    topics: str = "orders.events"
    group_id: str = "order-history"
    otel_exporter_otlp_endpoint: str | None = None   # sin endpoint, sin telemetría (tests)
    otel_service_name: str = "order-history"
