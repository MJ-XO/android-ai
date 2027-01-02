"""Step 09 check with real FastAPI and Gemini. Uses a throwaway database.

Run from server/:  .venv/bin/python test_server.py
"""

import os

# A tiny blank JPEG, to check that image input is accepted.
BLANK_JPEG = (
    "/9j/4AAQSkZJRgABAQAAAQABAAD/2wBDABALDA4MChAODQ4SERATGCgaGBYWGDEjJR0oOjM9PDkzODdA"
    "SFxOQERXRTc4UG1RV19iZ2hnPk1xeXBkeFxlZ2P/2wBDARESEhgVGC8aGi9jQjhCY2NjY2NjY2NjY2Nj"
    "Y2NjY2NjY2NjY2NjY2NjY2NjY2NjY2NjY2NjY2NjY2NjY2NjY2P/wAARCABAACADASIAAhEBAxEB/8QA"
    "HwAAAQUBAQEBAQEAAAAAAAAAAAECAwQFBgcICQoL/8QAtRAAAgEDAwIEAwUFBAQAAAF9AQIDAAQRBRIh"
    "MUEGE1FhByJxFDKBkaEII0KxwRVS0fAkM2JyggkKFhcYGRolJicoKSo0NTY3ODk6Q0RFRkdISUpTVFVW"
    "V1hZWmNkZWZnaGlqc3R1dnd4eXqDhIWGh4iJipKTlJWWl5iZmqKjpKWmp6ipqrKztLW2t7i5usLDxMXG"
    "x8jJytLT1NXW19jZ2uHi4+Tl5ufo6erx8vP09fb3+Pn6/8QAHwEAAwEBAQEBAQEBAQAAAAAAAAECAwQF"
    "BgcICQoL/8QAtREAAgECBAQDBAcFBAQAAQJ3AAECAxEEBSExBhJBUQdhcRMiMoEIFEKRobHBCSMzUvAV"
    "YnLRChYkNOEl8RcYGRomJygpKjU2Nzg5OkNERUZHSElKU1RVVldYWVpjZGVmZ2hpanN0dXZ3eHl6goOE"
    "hYaHiImKkpOUlZaXmJmaoqOkpaanqKmqsrO0tba3uLm6wsPExcbHyMnK0tPU1dbX2Nna4uPk5ebn6Onq"
    "8vP09fb3+Pn6/9oADAMBAAIRAxEAPwD0CiiigAooooAKKKKACiiigAooooAKKKKACiiigAooooA//9k="
)

os.environ["DB_PATH"] = ":memory:"

from fastapi.testclient import TestClient  # noqa: E402

import server  # noqa: E402  (loads .env)


def main() -> None:
    client = TestClient(server.app)
    assert client.post("/task", json={"prompt": "hi"}).status_code == 401, "auth is off"
    client.headers["Authorization"] = f"Bearer {server.AGENT_SHARED_SECRET}"

    r = client.post(
        "/task",
        json={"prompt": "Write a short email to Prof. Sharma requesting leave tomorrow"},
    )
    print(r.status_code, r.json())
    assert r.status_code == 200 and r.json()["kind"] == "email", "email draft failed"

    node = {
        "id": "com.android.settings:id/wifi", "text": "Wi-Fi", "desc": "",
        "cls": "TextView", "click": True, "edit": False, "box": [0, 400, 1080, 560],
    }
    r = client.post(
        "/step",
        json={
            "goal": "open Wi-Fi settings",
            "package": "com.android.settings",
            "ui_tree": [node],
            "screen": {"width": 1080, "height": 2400},
        },
    )
    print(r.status_code, r.json())
    assert r.status_code == 200 and r.json()["type"] == "tap", "step failed"

    # Also try the stronger model, so a wrong model name shows up now.
    r = client.post(
        "/step",
        json={"goal": "open Wi-Fi settings", "ui_tree": [node], "escalate": True},
    )
    print(r.status_code, r.json())
    assert r.status_code == 200, "escalation model failed"
    r = client.post(
        "/step",
        json={"goal": "open Wi-Fi settings", "screenshot_b64": BLANK_JPEG},
    )
    print(r.status_code, r.json())
    assert r.status_code == 200, "screenshot input failed"
    print("PASS")


if __name__ == "__main__":
    main()
