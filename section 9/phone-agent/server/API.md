# Gateway API (give this to the agents doing Steps 04, 05, 11, 12, 13)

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
