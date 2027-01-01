"""Step 08 check with the real sqlite-vec and Gemini. Uses a throwaway database.

Run from server/:  .venv/bin/python test_memory.py
"""

from pathlib import Path

from dotenv import load_dotenv

from memory import Memory

load_dotenv(Path(__file__).with_name(".env"))


def main() -> None:
    memory = Memory(":memory:")
    skill_id = memory.add_skill(
        name="whatsapp_message",
        intent_pattern="send a WhatsApp message to {contact} saying {message}",
        regex=r"whatsapp (?P<contact>\w+) saying (?P<message>.+)",
        target_pkg="com.whatsapp",
        steps_json="[]",
    )

    exact = memory.lookup("whatsapp Asha saying hello")
    assert exact and exact.match_type == "regex", "regex lookup failed"
    assert exact.slots == {"contact": "Asha", "message": "hello"}, exact.slots

    paraphrase = "text {contact} on WhatsApp with {message}"
    # Print the distances first, so you can tune DEFAULT_MAX_DISTANCE.
    memory.max_distance = 2.0
    near = memory.lookup(paraphrase)
    far = memory.lookup("turn on the flashlight")
    assert near and far, "vector search returned nothing (check GEMINI_API_KEY)"
    print(f"paraphrase distance: {near.distance:.3f}")
    print(f"unrelated distance:  {far.distance:.3f}")

    memory.max_distance = Memory(":memory:").max_distance
    near = memory.lookup(paraphrase)
    assert near and near.match_type == "semantic" and near.skill["id"] == skill_id, (
        "paraphrase missed: raise DEFAULT_MAX_DISTANCE"
    )
    assert memory.lookup("turn on the flashlight") is None, (
        "unrelated command matched: lower DEFAULT_MAX_DISTANCE"
    )
    print("PASS")


if __name__ == "__main__":
    main()
