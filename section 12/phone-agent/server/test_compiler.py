"""Step 12 check with real FastAPI and Gemini. Uses a throwaway database.

Run from server/:  .venv/bin/python test_compiler.py
"""

import os

os.environ["DB_PATH"] = ":memory:"

from fastapi.testclient import TestClient  # noqa: E402

import server  # noqa: E402  (loads .env)


def step(anchor, action, **selector):
    return {
        "state_fingerprint": {"package": "com.whatsapp", "anchors": [anchor]},
        "selector": selector or None,
        "action": action,
    }


def main() -> None:
    client = TestClient(server.app)
    client.headers["Authorization"] = f"Bearer {server.AGENT_SHARED_SECRET}"
    trajectory = {
        "goal": "send hello to Kaise on WhatsApp",
        "target_pkg": "com.whatsapp",
        "verified_success": True,
        "steps": [
            step("Chats", {"type": "tap"}, id="com.whatsapp:id/row", text="Kaise"),
            step("Message", {"type": "type", "text": "hello"}, id="com.whatsapp:id/entry"),
            step("Message", {"type": "tap"}, id="com.whatsapp:id/send"),
        ],
    }
    r = client.post("/skills/report", json={"trajectory": trajectory})
    print(r.status_code, r.json())
    assert r.status_code == 200, "report failed"

    # TestClient waits for background work, so the skill is ready now.
    skills = client.get("/skills/sync").json()["skills"]
    assert skills, "no skill was saved (see the log lines above)"
    print(skills[0]["intent_pattern"])
    print(skills[0]["regex"])
    assert "{" in skills[0]["intent_pattern"], "no slots were made"
    print("PASS")


if __name__ == "__main__":
    main()
