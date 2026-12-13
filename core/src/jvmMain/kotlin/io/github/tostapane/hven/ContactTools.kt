// Look up contacts locally. Only numbers and addresses the user supplied or the lookup
// returned in this chat can become recipients. The other app handles the final Send.
package io.github.tostapane.hven

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive

private const val MAX_SHOWN = 8

private val phonePattern = Regex("""\+?[0-9]{3,15}""")
val emailPattern = Regex("""[\w.+%-]+@[\w.-]+\.[a-zA-Z]{2,}""")

// Keep an international prefix, but reject extensions, service codes and arbitrary dial strings.
fun phoneNumber(raw: String): String? =
    raw.replace(Regex("""[ ().-]"""), "").takeIf { phonePattern.matches(it) }

// Contacts with every word in the name, the exact name first.
internal fun ContactSource.search(query: String): List<Contact> {
    val name = normalize(query)
    require(name.isNotEmpty()) { "Give a contact name." }
    return contacts { contact -> name.split(' ').all { it in normalize(contact) } }.sortedBy { normalize(it.name) != name }
}

// One per chat: only its recipients can be reused in a follow-up.
class ContactTools(private val source: ContactSource) {
    private val numbers = mutableMapOf<String, String>()
    private val emails = mutableSetOf<String>()

    // Remember explicit recipients separately from model output and tool results.
    fun rememberUserText(text: String) {
        Regex("""(?<![\w+])\+?\(?[0-9][0-9 ().-]*[0-9](?!\w)""").findAll(text).forEach { match ->
            phoneNumber(match.value)?.let { numbers.putIfAbsent(it, "") }
        }
        emailPattern.findAll(text).forEach { emails.add(it.value.lowercase()) }
    }

    // Contacts by name, or the one linked to a saved relationship such as mum.
    fun find(query: String, saved: Memory?): ToolResult.Finished = try {
        if (saved != null) ToolResult.Success("${saved.key} is ${usable(linked(saved))}")
        else {
            val matches = source.search(query)
            val more = if (matches.size > MAX_SHOWN) "\nMore matches. Ask for a more specific name." else ""
            ToolResult.Success(matches.take(MAX_SHOWN).joinToString("\n", transform = ::usable).ifEmpty { "No contact matches '$query'." } + more)
        }
    } catch (e: IllegalArgumentException) {
        ToolResult.Error(e.message ?: "Couldn't read contacts.")
    }

    // From now on in this chat the contact can be called and written to.
    private fun usable(contact: Contact): String {
        contact.numbers.forEach { numbers[it] = contact.name }
        contact.emails.forEach { emails += it.lowercase() }
        return contact.line()
    }

    // Never guesses from the saved name: that could be someone else with the same name.
    private fun linked(saved: Memory): Contact {
        val link = requireNotNull(saved.link) {
            "'${saved.key}' is saved as ${saved.value}, not linked to a contact. Save it again with remember, so the user picks the contact, or ask for the number."
        }
        return requireNotNull(source.linked(link)) {
            "The contact linked to '${saved.key}' (${saved.value}) is gone or has no number or email. Ask the user who it is now, then save it again with remember."
        }
    }

    // Prepares the action. messagingApp: the user's saved preference, for a message that doesn't name an app.
    fun prepare(call: ToolCall, messagingApp: String? = null): AppAction {
        val args = call.args
        val number = args["number"]?.let {
            phoneNumber(it.jsonPrimitive.content) ?: throw IllegalArgumentException("Give a valid phone number.")
        }
        require(number == null || number in numbers) { "Unknown number. Use find_contact or ask for the number." }
        return when (call.name) {
            "call" -> {
                val phone = requireNotNull(number)
                val name = numbers.getValue(phone)
                val label = if (name.isBlank()) phone else "$name ($phone)"
                AppAction(AppRequest.Call(phone), "Calling $label.", "Call $label?")
            }
            "add_contact" -> {
                val name = args.text("name").trim()
                require(name.isNotBlank()) { "Give a contact name." }
                val email = args["email"]?.let { address(it.jsonPrimitive.content) }
                AppAction(AppRequest.NewContact(name, requireNotNull(number), email), "Contact form ready for $name. Tap Save to add it.")
            }
            "draft_message" -> message(args, number, messagingApp ?: "sms")
            "draft_email" -> email(args)
            else -> throw IllegalArgumentException("Unknown contact action.")
        }
    }

    // Reject a guessed address even if it looks like a valid email.
    private fun address(raw: String): String {
        val email = raw.trim()
        require(email.lowercase() in emails) { "Unknown email. Use find_contact or ask for the address." }
        return email
    }

    private fun email(args: JsonObject): AppAction {
        val to = args["to"]?.let { address(it.jsonPrimitive.content) }.orEmpty()
        val body = args.text("body")
        require(body.isNotBlank()) { "Give an email body." }
        return AppAction(AppRequest.Email(to, args["subject"]?.jsonPrimitive?.content.orEmpty(), body), "Email draft ready. Review it and press Send.")
    }

    // Signal can't be opened on a chat, so even with a number the user picks it there.
    private fun message(args: JsonObject, number: String?, usual: String): AppAction {
        val text = args.text("text")
        require(text.isNotBlank()) { "Give the message text." }
        val app = args["app"]?.jsonPrimitive?.content ?: usual
        require(app in messagingApps) { "Unknown messaging app." }
        val details = draftDetails(app, number, number?.let(numbers::getValue).orEmpty(), text)
        val draft = AppRequest.Draft(app, number.takeUnless { app == "signal" }, text)
        val line = when {
            app == "sms" -> "SMS draft ready. Review it and press Send."
            draft.number == null -> "Choose the recipient in $app, then review and press Send."
            else -> "Draft requested in $app. Review it and press Send."
        }
        require(app == "sms" || draft.number?.startsWith('+') != false) { "Give the international number with its country code." }
        return AppAction(draft, line, details = details)
    }
}

// What the approval dialog shows.
internal fun draftDetails(app: String, number: String?, name: String, text: String): String {
    val recipient = if (number == null || app == "signal") "you choose in the app" else "$name $number".trim()
    return "App: $app\nTo: $recipient\nText: $text"
}
