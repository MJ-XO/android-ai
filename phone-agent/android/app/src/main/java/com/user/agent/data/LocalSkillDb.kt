package com.user.agent.data

import android.content.Context
import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Transaction
import java.util.Locale
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** Mirror of the server `skills` table (Step 08). */
@Entity(tableName = "skills")
data class SkillEntity(
    @PrimaryKey val id: Long,
    val name: String,
    @ColumnInfo(name = "intent_pattern") val intentPattern: String,
    val regex: String,
    @ColumnInfo(name = "target_pkg") val targetPkg: String,
    @ColumnInfo(name = "steps_json") val stepsJson: String,
    @ColumnInfo(name = "success_count") val successCount: Int,
    @ColumnInfo(name = "fail_count") val failCount: Int,
    val status: String,
)

@Entity(tableName = "device_facts")
data class DeviceFact(
    @PrimaryKey val key: String,
    val value: String,
    @ColumnInfo(name = "updated_at") val updatedAt: Long,
)

@Dao
interface SkillDao {
    @Query("SELECT * FROM skills WHERE status = 'active'")
    suspend fun activeSkills(): List<SkillEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(skills: List<SkillEntity>)

    @Query("DELETE FROM skills")
    suspend fun deleteAll()

    @Transaction
    suspend fun replaceAll(skills: List<SkillEntity>) {
        deleteAll()
        insertAll(skills)
    }

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun putFact(fact: DeviceFact)

    @Query("SELECT * FROM device_facts")
    suspend fun facts(): List<DeviceFact>
}

@Database(entities = [SkillEntity::class, DeviceFact::class], version = 1, exportSchema = false)
abstract class LocalSkillDb : RoomDatabase() {
    abstract fun skills(): SkillDao

    companion object {
        @Volatile private var instance: LocalSkillDb? = null

        fun get(context: Context): LocalSkillDb = instance ?: synchronized(this) {
            instance ?: Room.databaseBuilder(
                context.applicationContext, LocalSkillDb::class.java, "local_skills.db"
            ).build().also { instance = it }
        }
    }
}

data class SkillMatch(val skill: SkillEntity, val slots: Map<String, String>)

/** Local matching and sync parsing. No network, no Android. */
object SkillMatcher {

    /** Null = the reply was not a skill list, so keep what we have. */
    fun parseSync(reply: JsonElement): List<SkillEntity>? {
        val rows = (reply as? JsonArray ?: (reply as? JsonObject)?.get("skills") as? JsonArray)
            ?: return null
        return rows.mapNotNull { row ->
            val o = row as? JsonObject ?: return@mapNotNull null
            fun text(key: String) = (o[key] as? JsonPrimitive)?.contentOrNull
            // server.py returns "steps" as a JSON array; also accept legacy "steps_json".
            val steps = text("steps_json")
                ?: (o["steps_json"] as? JsonArray)?.toString()
                ?: (o["steps"] as? JsonArray)?.toString()
                ?: text("steps")
            SkillEntity(
                id = text("id")?.toLongOrNull() ?: return@mapNotNull null,
                name = text("name") ?: "",
                intentPattern = text("intent_pattern") ?: "",
                regex = text("regex") ?: return@mapNotNull null,
                targetPkg = text("target_pkg") ?: "",
                stepsJson = steps ?: return@mapNotNull null,
                successCount = text("success_count")?.toIntOrNull() ?: 0,
                failCount = text("fail_count")?.toIntOrNull() ?: 0,
                status = text("status") ?: "active",
            )
        }
    }

    fun match(command: String, skills: List<SkillEntity>): SkillMatch? {
        val text = command.trim().trimEnd('.', '!', '?').replace(Regex("\\s+"), " ")
        return skills
            .sortedByDescending { it.successCount - it.failCount }
            .firstNotNullOfOrNull { skill ->
                slotsFor(skill, text)?.let { SkillMatch(skill, it) }
            }
    }

    private fun slotsFor(skill: SkillEntity, text: String): Map<String, String>? {
        if (skill.regex.isBlank()) return null
        val (pattern, named) = fromPython(skill.regex)
        val regex = try {
            Regex(pattern, RegexOption.IGNORE_CASE)
        } catch (e: IllegalArgumentException) {
            return null
        }
        if (regex.matches("")) return null // matches anything: too risky
        val found = regex.matchEntire(text) ?: return null
        // No named groups: take {slot} names from the intent pattern, in order.
        val names = named.ifEmpty {
            Regex("\\{(\\w+)\\}").findAll(skill.intentPattern)
                .mapIndexed { i, m -> m.groupValues[1].lowercase(Locale.ROOT) to i + 1 }
                .toMap()
        }
        return names.mapNotNull { (name, group) ->
            found.groups.takeIf { group < it.size }?.get(group)?.value?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?.let { name to it }
        }.toMap()
    }

    /**
     * The server writes Python regex: (?P<alarm_time>...). Java rejects that, and
     * rejects "_" in group names. So make them plain groups and remember the numbers.
     */
    internal fun fromPython(source: String): Pair<String, Map<String, Int>> {
        val out = StringBuilder()
        val names = mutableMapOf<String, Int>()
        val namedStart = Regex("\\(\\?P?<([A-Za-z_]\\w*)>")
        var group = 0
        var inClass = false
        var i = 0
        while (i < source.length) {
            val c = source[i]
            if (c == '\\' && i + 1 < source.length) {
                out.append(c).append(source[i + 1])
                i += 2
                continue
            }
            if (!inClass && c == '(') {
                val named = namedStart.find(source, i)?.takeIf { it.range.first == i }
                if (named != null) {
                    names[named.groupValues[1].lowercase(Locale.ROOT)] = ++group
                    out.append('(')
                    i = named.range.last + 1
                    continue
                }
                if (source.getOrNull(i + 1) != '?') group++
            }
            if (c == '[') inClass = true else if (c == ']') inClass = false
            out.append(c)
            i++
        }
        return out.toString() to names
    }
}
