# Gateway API (give this to the agents doing Steps 04, 05, 11 and 13)

All routes need `Authorization: Bearer <AGENT_SHARED_SECRET>`.

## POST /step
Request:
`{goal, package?, ui_tree: [node], history: [any object], stall_count, escalate, screenshot_b64?, screen?: {width, height}, use_skills}`

- `ui_tree` nodes are exactly what `dumpTreeJson()` returns (pixel boxes).
- Call `/device/sync` once first, or send `screen`. Without it, no coordinates come back.
- Send `use_skills: false` when repairing one broken replay step.

Reply is ONE of:
- Action: `{type, reason, model?, target_id?, target_desc?, target_text?, x?, y?, x2?, y2?, text?, package?, uri?, command?}`
  - `type`: tap, type, swipe, shell, intent, need_screenshot, done, ask_user
  - coordinates are real screen pixels
- Saved skill: `{type: "skill", skill_id, target_pkg, steps, slots, reason}`.
  **Step 11 must handle this type.** Replay it, or call again with `use_skills: false`.

The phone's SafetyGate must check every action AND every skill step.

## POST /task
- `{prompt, now}` where `now` is like `2027-01-01T09:43:00+05:30`
- Reply by `kind`:
  - `email`: `{email: {to, subject, body}, reply}` (nothing is sent)
  - `schedule`: `{events: [...], reply}`. Events use `ScheduleEvent` names, except `date` is `YYYY-MM-DD` (phone turns it into `epochDate`).
  - `notes`: `{sources: [path], reply}`
  - `answer`, `custom`: `{reply}`
- To send mail, after the user taps approve: `{send_email: {to, subject, body}}`

## POST /device/sync
`{apps: {"spotify": "com.spotify.music"}, screen: {width: 1080, height: 2400}}`

## POST /feedback
Any of: `{preferences: {key: value}, broken_skill_id, lesson: {pkg, context_sig, lesson}}`

## GET /skills/sync
`{skills: [{id, name, intent_pattern, regex, target_pkg, steps, success_count, fail_count}]}`

- This is the full list of active skills. Delete local skills that are not in it.
- Kotlin: `Regex(regex, RegexOption.IGNORE_CASE).matchEntire(command.trim())`.
  Slot names are the group names.

Each item in `steps`:
`{state_fingerprint: {package, anchors: [string]}, selector: {id?, desc?, text?}, action: {type, ...}, slot_key}`

- Before a step runs, replace every `{slot}` in `action.text`, `selector.text` and `selector.desc`.
  One step can hold more than one slot (`slot_key` names only the first).
- Saved skills from `/step` use this same shape.

## POST /skills/report
After a replay: `{skill_id, result: "success" | "fail"}`

After a new task the phone has checked really worked:
```
{"trajectory": {"goal": "...", "target_pkg": "...", "verified_success": true,
  "steps": [{"state_fingerprint": {"package": "...", "anchors": ["id or text", "..."]},
             "selector": {"id": "...", "desc": "...", "text": "..."},
             "action": {"type": "tap"}}]}}
```
- `selector` comes from the node that was really used. A tap found only by x,y is never learned.
- `action` fields: `text` (type), `command` (shell), `package`/`uri` (intent), `x,y,x2,y2` (swipe).
