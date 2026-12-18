"""La PROYECCIÓN del historial (CQRS, lab 14), alimentada por los eventos de DOMINIO de pedidos.

Pedidos publica dos eventos en orders.events (por su outbox):
  - OrderPlaced        → el pedido entra a la vista, "EN PROCESO" mientras corre la saga.
  - OrderStatusChanged → la saga terminó: APPROVED, REJECTED, CANCELLED o EXPIRED.

Igual que en el lab 14: idempotente (eventId), tolera el desorden (cada evento escribe SUS campos y el
estado se deriva) y guarda la versión más alta vista, para "leer lo que escribí".
"""
import re
from datetime import UTC, datetime

from pymongo import ASCENDING, DESCENDING
from pymongo.database import Database
from pymongo.errors import DuplicateKeyError

# Mientras no llegue el final de la saga, el pedido está PENDING.
STATUS_PIPELINE = [{"$set": {"status": {"$ifNull": ["$finalStatus", "PENDING"]}}}]


def _fields_for(event: dict) -> dict:
    payload = event["payload"]
    version = payload.get("version", 1)
    match event["type"]:
        case "OrderPlaced":
            items = [{"sku": i["sku"], "name": i["name"], "quantity": i["quantity"]} for i in payload["items"]]
            return {"$set": {"customerId": payload["customerId"], "createdAt": payload["createdAt"],
                             "items": items, "total": payload["total"], "currency": payload.get("currency", "PEN"),
                             "summary": ", ".join(f"{i['quantity']} × {i['name']}" for i in items),
                             "searchText": " ".join(i["name"] for i in items).lower()},
                    "$max": {"orderVersion": version}}
        case "OrderStatusChanged":
            return {"$set": {"customerId": payload["customerId"], "finalStatus": payload["status"],
                             "finishedAt": event.get("occurredAt")},
                    "$max": {"orderVersion": version}}
        case _:
            return {}


class Projection:
    def __init__(self, db: Database):
        self.orders = db["orders_view"]
        self.meta = db["projection_status"]
        self.orders.create_index([("customerId", ASCENDING), ("createdAt", DESCENDING)])
        self.orders.create_index("status")

    def apply(self, event: dict) -> bool:
        """Aplica el evento. Devuelve False si ya estaba aplicado (reentrega de Kafka)."""
        update = _fields_for(event)
        if not update:
            return False
        order_id, event_id = event["aggregateId"], event["eventId"]
        update.setdefault("$set", {})["updatedAt"] = datetime.now(UTC).isoformat()
        update["$addToSet"] = {"appliedEvents": event_id}
        try:
            result = self.orders.update_one({"_id": order_id, "appliedEvents": {"$ne": event_id}}, update, upsert=True)
        except DuplicateKeyError:
            return False
        if result.matched_count == 0 and result.upserted_id is None:
            return False
        self.orders.update_one({"_id": order_id}, STATUS_PIPELINE)
        self.meta.update_one({"_id": "order-history"},
                             {"$set": {"lastEventAt": event.get("occurredAt"),
                                       "lastAppliedAt": datetime.now(UTC).isoformat()},
                              "$inc": {"eventsApplied": 1}}, upsert=True)
        return True

    @staticmethod
    def _view(doc: dict) -> dict:
        doc = dict(doc)
        doc["id"] = doc.pop("_id")
        for internal in ("appliedEvents", "searchText", "finalStatus"):
            doc.pop(internal, None)
        return doc

    def get(self, order_id: str) -> dict | None:
        doc = self.orders.find_one({"_id": order_id})
        return self._view(doc) if doc else None

    def search(self, customer_id: str, status: str | None = None, text: str | None = None, limit: int = 50) -> list[dict]:
        query: dict = {"customerId": customer_id, "createdAt": {"$exists": True}}
        if status:
            query["status"] = status
        if text:
            query["searchText"] = {"$regex": re.escape(text.lower())}
        return [self._view(d) for d in self.orders.find(query).sort("createdAt", DESCENDING).limit(limit)]

    def status(self) -> dict:
        meta = self.meta.find_one({"_id": "order-history"}) or {}
        return {"documents": self.orders.count_documents({}), "eventsApplied": meta.get("eventsApplied", 0),
                "lastEventAt": meta.get("lastEventAt"), "lastAppliedAt": meta.get("lastAppliedAt")}
