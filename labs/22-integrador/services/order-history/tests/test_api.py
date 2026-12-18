import threading
import time

from fastapi.testclient import TestClient

from app.api import create_app
from app.config import Settings
from app.projection import Projection
from tests.test_projection import finished, placed


def client_for(mongo_url):
    return TestClient(create_app(Settings(mongo_url=mongo_url, mongo_db="history_test")))


def test_without_the_gateway_identity_it_is_401(mongo_url, db):
    assert client_for(mongo_url).get("/api/history").status_code == 401


def test_each_customer_sees_only_their_orders(mongo_url, db):
    projection = Projection(db)
    projection.apply(placed("o-1", "ana", "e-1"))
    client = client_for(mongo_url)

    assert [o["id"] for o in client.get("/api/history", headers={"X-User": "ana"}).json()] == ["o-1"]
    assert client.get("/api/history", headers={"X-User": "carla"}).json() == []
    assert client.get("/api/history/o-1", headers={"X-User": "carla"}).status_code == 404


def test_read_your_writes_waits_for_the_version(mongo_url, db):
    projection = Projection(db)
    projection.apply(placed())
    client = client_for(mongo_url)

    def later():
        time.sleep(0.5)
        projection.apply(finished("APPROVED"))

    threading.Thread(target=later).start()
    start = time.monotonic()
    response = client.get("/api/history/o-1?minVersion=2&waitMs=5000", headers={"X-User": "ana"})

    assert response.status_code == 200
    assert response.json()["status"] == "APPROVED"
    assert 0.4 < time.monotonic() - start < 3


def test_read_your_writes_gives_up_after_the_wait(mongo_url, db):
    response = client_for(mongo_url).get("/api/history/nope?minVersion=1&waitMs=300", headers={"X-User": "ana"})

    assert response.status_code == 404
    assert response.json()["code"] == "NOT_YET_PROJECTED"
