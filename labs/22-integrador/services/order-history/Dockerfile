# syntax=docker/dockerfile:1
# Una imagen, dos procesos: la API de consulta (por defecto) y el proyector (python -m app.projector).
FROM python:3.13.15-slim
COPY --from=astral/uv:0.11.32 /uv /bin/uv

ENV PYTHONDONTWRITEBYTECODE=1 \
    PYTHONUNBUFFERED=1 \
    UV_COMPILE_BYTECODE=1 \
    UV_LINK_MODE=copy \
    UV_PYTHON_DOWNLOADS=never \
    PATH="/app/.venv/bin:$PATH"

WORKDIR /app

COPY pyproject.toml uv.lock ./
RUN --mount=type=cache,target=/root/.cache/uv uv sync --locked --no-dev --no-install-project

COPY app ./app
# La telemetría del kit del lab 22 (shared/python/saga_kit), vía additional_contexts de Compose.
COPY --from=shared python/saga_kit ./saga_kit

RUN useradd --uid 1001 --no-create-home app
USER 1001

EXPOSE 8000
CMD ["uvicorn", "app.api:create_app", "--factory", "--host", "0.0.0.0", "--port", "8000"]
