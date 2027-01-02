package com.user.agent.system

import android.app.Notification
import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

sealed class NotifCommand {
    data class Read(val app: String?, val messagesOnly: Boolean) : NotifCommand()
    data class Reply(val name: String, val text: String) : NotifCommand()
}

private val READ = Regex(
    """read (?:my |the )?(?:last|latest) (?:(.+?) )?(message|notification)[.?!]?""",
    RegexOption.IGNORE_CASE
)
private val REPLY = Regex("""reply to (.+?) (?:saying|with) (.+)""", RegexOption.IGNORE_CASE)

fun notifCommand(text: String): NotifCommand? {
    READ.matchEntire(text.trim())?.let { m ->
        return NotifCommand.Read(
            m.groupValues[1].ifEmpty { null },
            m.groupValues[2].equals("message", ignoreCase = true)
        )
    }
    return REPLY.matchEntire(text.trim())?.let { m ->
        NotifCommand.Reply(m.groupValues[1], m.groupValues[2])
    }
}

/** Reads and answers notifications that are still showing. Nothing is stored or sent out. */
class AgentNotifListener : NotificationListenerService() {
    override fun onListenerConnected() {
        instance = this
    }

    override fun onListenerDisconnected() {
        instance = null
    }

    private fun recent(): List<StatusBarNotification> =
        activeNotifications.orEmpty()
            .filter {
                it.packageName != packageName && !it.isOngoing &&
                    it.notification.flags and Notification.FLAG_GROUP_SUMMARY == 0
            }
            .sortedByDescending { it.postTime }

    private fun appName(item: StatusBarNotification): String = try {
        packageManager.getApplicationLabel(
            packageManager.getApplicationInfo(item.packageName, 0)
        ).toString()
    } catch (e: Exception) {
        item.packageName
    }

    private fun sender(item: StatusBarNotification): String =
        item.notification.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()

    private fun read(command: NotifCommand.Read): String {
        val item = recent().firstOrNull {
            (command.app == null || appName(it).contains(command.app, ignoreCase = true)) &&
                (!command.messagesOnly || it.notification.category == Notification.CATEGORY_MESSAGE)
        } ?: return "I found nothing new to read."
        val extras = item.notification.extras
        val body = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)
            ?: extras.getCharSequence(Notification.EXTRA_TEXT) ?: "no text"
        return "From ${sender(item)} on ${appName(item)}: $body"
    }

    private fun reply(context: Context, command: NotifCommand.Reply): String {
        // The name must match exactly, so a message does not go to the wrong person.
        val matches = recent().filter { sender(it).equals(command.name, ignoreCase = true) }
            .mapNotNull { item ->
                val action = item.notification.actions?.firstOrNull { a ->
                    a.remoteInputs?.any { it.allowFreeFormInput } == true
                }
                action?.let { item to it }
            }
        if (matches.map { it.first.packageName }.distinct().size > 1) {
            return "${command.name} is in more than one app. Please reply by hand."
        }
        val (item, action) = matches.firstOrNull()
            ?: return "I can't reply to ${command.name} from the notifications."
        val inputs: Array<RemoteInput> = action.remoteInputs
        val results = Bundle()
        inputs.filter { it.allowFreeFormInput }
            .forEach { results.putCharSequence(it.resultKey, command.text) }
        val intent = Intent()
        RemoteInput.addResultsToIntent(inputs, intent, results)
        action.actionIntent.send(context, 0, intent)
        return "Sent to ${command.name} on ${appName(item)}: ${command.text}"
    }

    companion object {
        @Volatile private var instance: AgentNotifListener? = null

        /** Null if [text] is not a notification command. */
        fun handle(context: Context, text: String): String? {
            val command = notifCommand(text) ?: return null
            val service = instance ?: return "Please turn on notification access for me."
            return when (command) {
                is NotifCommand.Read -> service.read(command)
                is NotifCommand.Reply -> service.reply(context, command)
            }
        }
    }
}
