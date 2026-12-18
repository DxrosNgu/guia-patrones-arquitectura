from app.projection import Projection


def placed(order_id="o-1", customer="ana", event_id="e-1"):
    return {"eventId": event_id, "type": "OrderPlaced", "aggregateId": order_id, "occurredAt": "2026-12-18T10:00:00Z",
            "payload": {"customerId": customer, "createdAt": "2026-12-18T10:00:00Z", "total": 125.3, "currency": "PEN",
                        "version": 1, "items": [{"sku": "INV-001", "name": "Paraguas solar", "quantity": 2, "unitPrice": 49.9},
                                                {"sku": "INV-004", "name": "Taza que avisa cuando se enfría",
                                                 "quantity": 1, "unitPrice": 25.5}]}}


def finished(status="APPROVED", order_id="o-1", customer="ana", event_id="e-2", version=2):
    return {"eventId": event_id, "type": "OrderStatusChanged", "aggregateId": order_id,
            "occurredAt": "2026-12-18T10:00:05Z", "payload": {"customerId": customer, "status": status, "version": version}}


def test_an_order_placed_is_in_process_until_the_saga_ends(db):
    projection = Projection(db)

    projection.apply(placed())

    doc = projection.get("o-1")
    assert doc["status"] == "PENDING"
    assert doc["summary"] == "2 × Paraguas solar, 1 × Taza que avisa cuando se enfría"
    assert doc["orderVersion"] == 1


def test_the_end_of_the_saga_sets_the_final_status_and_version(db):
    projection = Projection(db)
    projection.apply(placed())

    projection.apply(finished("REJECTED"))

    doc = projection.get("o-1")
    assert (doc["status"], doc["orderVersion"]) == ("REJECTED", 2)


def test_a_repeated_event_is_applied_once(db):
    projection = Projection(db)

    assert projection.apply(placed()) is True
    assert projection.apply(placed()) is False


def test_the_end_arriving_first_still_gives_the_right_document(db):
    projection = Projection(db)

    projection.apply(finished("APPROVED"))
    projection.apply(placed())

    doc = projection.get("o-1")
    assert (doc["status"], doc["orderVersion"], doc["total"]) == ("APPROVED", 2, 125.3)


def test_each_customer_searches_only_their_orders(db):
    projection = Projection(db)
    projection.apply(placed("o-1", "ana", "e-1"))
    projection.apply(placed("o-2", "carla", "e-2"))
    projection.apply(finished("APPROVED", "o-1", "ana", "e-3"))

    assert [o["id"] for o in projection.search("ana")] == ["o-1"]
    assert [o["id"] for o in projection.search("ana", status="APPROVED", text="TAZA".lower())] == ["o-1"]
    assert projection.search("ana", status="REJECTED") == []
