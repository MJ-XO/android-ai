package com.user.agent.core

import com.user.agent.data.SkillDao
import com.user.agent.data.SkillMatch
import com.user.agent.data.SkillMatcher
import java.io.IOException
import java.util.Locale
import kotlinx.coroutines.delay
import kotlinx.serialization.json.*

/** Tier 2: replays a learned skill on the phone. Cloud is used only to fix a broken step. */
class SkillReplayer(
    private val dao: SkillDao,
    private val client: AgentLoopClient,
    private val device: LoopDevice,
) {
    private class Step(val fingerprint: JsonObject?, val selector: JsonObject?, val action: JsonObject)

    /** Pull skills from the server. Throws IOException when offline; old skills stay. */
    suspend fun sync() {
        SkillMatcher.parseSync(client.get("/skills/sync"))?.let { dao.replaceAll(it) }
    }

    /** Null = no local skill for this command, so pass to the next tier. */
    suspend fun tryRun(command: String): LoopResult? {
        val match = SkillMatcher.match(command, dao.activeSkills()) ?: return null
        return runMatch(match)
    }

    /** Replays a skill matched on the server (returned by POST /step with type="skill"). */
    suspend fun replayRemoteSkill(payload: JsonObject): LoopResult? {
        val skillId = (payload["skill_id"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull() ?: return null
        val stepsArray = payload["steps"] as? JsonArray ?: return null
        val targetPkg = payload.str("target_pkg") ?: ""
        val name = payload.str("name") ?: payload.str("reason") ?: "skill_$skillId"
        val slots = (payload["slots"] as? JsonObject)?.entries?.mapNotNull { (k, v) ->
            (v as? JsonPrimitive)?.contentOrNull?.let { k.lowercase(Locale.ROOT) to it }
        }?.toMap().orEmpty()

        val entity = com.user.agent.data.SkillEntity(
            id = skillId,
            name = name,
            intentPattern = "",
            regex = "",
            targetPkg = targetPkg,
            stepsJson = stepsArray.toString(),
            successCount = 1,
            failCount = 0,
            status = "active",
        )
        return runMatch(SkillMatch(entity, slots))
    }

    private suspend fun runMatch(match: SkillMatch): LoopResult? {
        // Fill every slot before touching the phone. A broken skill goes to the next tier.
        val steps = prepare(match) ?: return null
        var verdict: String? = null
        val result = client.session { replay(match, steps) { verdict = it } }
        // No verdict on STOP or "not allowed": that is not the skill's fault.
        verdict?.let { report(match.skill.id, it) }
        return result
    }

    private suspend fun replay(
        match: SkillMatch,
        steps: List<Step>,
        verdict: (String) -> Unit,
    ): LoopResult {
        openTarget(match.skill.targetPkg, steps.first())?.let { return it }

        for ((index, step) in steps.withIndex()) {
            var repairs = 0
            while (true) {
                if (waitUntilReady(step)) {
                    val problem = client.performSaved(step.action) ?: break
                    if (!problem.retryable()) return problem
                }
                if (repairs++ == MAX_REPAIRS) {
                    verdict("fail")
                    return LoopResult.Failed("Step ${index + 1} of '${match.skill.name}' broke")
                }
                when (val fix = client.repairInSession(repairGoal(match, step))) {
                    is LoopResult.Done -> {
                        // Same target = the step itself is done. Else it cleared a popup.
                        if (fix.trajectory.isEmpty() || fix.trajectory.any { same(it, step) }) break
                    }
                    is LoopResult.Failed -> if (!fix.retryable()) return fix
                    is LoopResult.SkillMatch -> Unit
                    else -> return fix
                }
            }
        }
        verdict("success")
        return LoopResult.Done("Done: ${match.skill.name}", emptyList())
    }

    private fun LoopResult.retryable() =
        this is LoopResult.Failed && reason == AgentLoopClient.NOT_DONE

    /** If the skill starts inside its app and we are elsewhere, open the app. */
    private suspend fun openTarget(target: String, first: Step): LoopResult? {
        val start = first.fingerprint?.str("package")
        if (target.isEmpty() || start != target || device.activePackage() == target) return null
        return client.performSaved(buildJsonObject {
            put("type", JsonPrimitive("intent"))
            put("intent", buildJsonObject { put("package", JsonPrimitive(target)) })
        })?.takeUnless { it.retryable() }
    }

    /** Screens take time to load, so look a few times before calling it drift. */
    private suspend fun waitUntilReady(step: Step): Boolean {
        // These do not depend on what is on screen.
        if (step.action.str("type") in setOf("intent", "shell")) return true
        repeat(TRIES) {
            if (ready(step)) return true
            delay(POLL_MS)
        }
        return false
    }

    private fun ready(step: Step): Boolean {
        val tree = device.tree()
        step.fingerprint?.let { print ->
            val pkg = print.str("package")
            if (pkg != null && pkg != device.activePackage()) return false
            val anchors = (print["anchors"] as? JsonArray).orEmpty()
                .mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            val seen = tree.filterIsInstance<JsonObject>()
                .flatMap { listOfNotNull(it.str("id"), it.str("text")) }
                .toSet()
            if (anchors.count { it in seen } < minOf(2, anchors.size)) return false
        }
        val selector = step.selector ?: return step.action.str("type") != "tap"
        return findBySelector(tree, selector) != null
    }

    private fun prepare(match: SkillMatch): List<Step>? {
        val raw = try {
            Json.parseToJsonElement(match.skill.stepsJson) as? JsonArray
        } catch (e: IllegalArgumentException) {
            null
        } ?: return null

        return raw.map { element ->
            val o = element as? JsonObject ?: return null
            val saved = o["action"] as? JsonObject ?: return null
            val type = saved.str("type") ?: return null
            val slot = o.str("slot_key")?.trim('{', '}')?.lowercase(Locale.ROOT)
            // A spoken value must never end up inside a shell command.
            if (type == "shell" && (slot != null || SLOT.containsMatchIn(saved.toString()))) return null

            val selector = (o["selector"] as? JsonObject)?.let { fill(it, match.slots) as? JsonObject ?: return null }
            val filled = fill(saved, match.slots) as? JsonObject ?: return null
            val action = filled.toMutableMap()
            // Saved skills use selectors, never old pixel positions.
            if (type == "tap" || type == "type") listOf("x", "y", "coord_space").forEach { action.remove(it) }
            action.remove("selector")
            if (selector != null) action["selector"] = selector
            if (type == "type" && slot != null) {
                action["text"] = JsonPrimitive(match.slots[slot] ?: return null)
            }
            val print = (o["state_fingerprint"] as? JsonObject)?.let { fill(it, match.slots) as? JsonObject }
            Step(print, selector, JsonObject(action))
        }.takeIf { it.isNotEmpty() }
    }

    /** Puts slot values into every "{name}". Null if a value is missing. */
    private fun fill(element: JsonElement, slots: Map<String, String>): JsonElement? = when (element) {
        is JsonObject -> element.entries
            .map { (k, v) -> k to (fill(v, slots) ?: return null) }
            .let { JsonObject(it.toMap()) }
        is JsonArray -> JsonArray(element.map { fill(it, slots) ?: return null })
        is JsonPrimitive -> {
            val text = element.contentOrNull
            if (text == null || !SLOT.containsMatchIn(text)) element
            else if (SLOT.findAll(text).any { it.groupValues[1].lowercase(Locale.ROOT) !in slots }) null
            else JsonPrimitive(SLOT.replace(text) { slots.getValue(it.groupValues[1].lowercase(Locale.ROOT)) })
        }
    }

    private fun repairGoal(match: SkillMatch, step: Step): String {
        val what = listOfNotNull(
            step.action.str("type"),
            step.selector?.let { "on $it" },
            step.action.str("text")?.let { "with text \"$it\"" },
        ).joinToString(" ")
        return "Do only ONE action. Task: ${match.skill.name}. Stuck step: $what. " +
            "If a popup is in the way, close it. If the step is already done, answer done."
    }

    private fun same(done: TrajectoryStep, step: Step): Boolean {
        if (done.action.str("type") != step.action.str("type")) return false
        val wanted = step.selector ?: return true
        val used = done.selector ?: return false
        val key = listOf("id", "desc", "text").firstOrNull { wanted.str(it) != null } ?: return false
        return wanted.str(key) == used.str(key)
    }

    private suspend fun report(skillId: Long, result: String) {
        try {
            client.post("/skills/report", buildJsonObject {
                put("skill_id", JsonPrimitive(skillId))
                put("result", JsonPrimitive(result))
            })
        } catch (e: IOException) {
            // Offline replay still counts. Only the score is lost.
        }
    }

    private fun JsonObject.str(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotEmpty() }

    private companion object {
        val SLOT = Regex("\\{([A-Za-z_]\\w*)\\}")
        const val MAX_REPAIRS = 3
        const val TRIES = 10
        const val POLL_MS = 300L
    }
}
