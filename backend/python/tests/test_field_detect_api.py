from fastapi import FastAPI
from fastapi.testclient import TestClient

from smartbi.api.field import router


def test_detect_fields_through_http():
    app = FastAPI()
    app.include_router(router, prefix="/api/field")
    with TestClient(app) as client:
        response = client.post(
            "/api/field/detect",
            json={"headers": ["产品", "数量"], "rows": [["苹果", 12], ["梨", 23]]},
        )

    assert response.status_code == 200
    payload = response.json()
    assert payload["success"] is True, payload
    assert [(field["fieldName"], field["dataType"]) for field in payload["fields"]] == [
        ("产品", "string"),
        ("数量", "integer"),
    ]
