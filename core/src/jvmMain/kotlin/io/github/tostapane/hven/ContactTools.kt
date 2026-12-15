// Looks up contacts locally. A recipient is one clear contact or saved relationship, or a number or address that the user gave or a
// lookup returned in this chat: never one the model made up. The other app handles the final Send.
package io.github.tostapane.hven

import kotlinx.serialization.json.JsonObject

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

// Who a call or a draft goes to: a number or an email address. name: empty if the user only gave the address.
private class Recipient(val address: String, val name: String)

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
            ToolResult.Success(show(source.search(query)).ifEmpty { "No contact matches '$query'." })
        }
    } catch (e: IllegalArgumentException) {
        ToolResult.Error(e.message ?: "Couldn't read contacts.")
    }

    private fun show(contacts: List<Contact>) = contacts.take(MAX_SHOWN).joinToString("\n", transform = ::usable) +
        if (contacts.size > MAX_SHOWN) "\nMore matches. Ask for a more specific name." else ""

    // From now on in this chat the contact's numbers and addresses can be used.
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

    // Prepares the action. person: the saved relationship that "to" stands for. messagingApp: the user's saved preference, for a
    // message that doesn't name an app.
    fun prepare(call: ToolCall, person: Memory?, messagingApp: String?, trace: Trace): AppAction {
        val args = call.args
        val to = args.find("to")?.let { recipient(it, person, email = call.name == "draft_email", trace) }
        trace.target = to?.address
        return when (call.name) {
            "call" -> {
                val phone = requireNotNull(to).address
                val label = if (to.name.isBlank()) phone else "${to.name} ($phone)"
                AppAction(AppRequest.Call(phone), "Calling $label.", "Call $label?")
            }
            "add_contact" -> {
                val name = args.text("name").trim()
                require(name.isNotBlank()) { "Give a contact name." }
                val email = args.find("email")?.let(::address)
                AppAction(AppRequest.NewContact(name, number(args.text("number")), email), "Contact form ready for $name. Tap Save to add it.")
            }
            "draft_message" -> message(args, to, messagingApp ?: "sms")
            "draft_email" -> email(args, to)
            else -> throw IllegalArgumentException("Unknown contact action.")
        }
    }

    // A name has to mean one contact with one number or address, with every word whole: "Jo" isn't "John". Otherwise the model gets the
    // choices, which it can then use.
    private fun recipient(to: String, person: Memory?, email: Boolean, trace: Trace): Recipient {
        if (!isName(to)) return if (email) Recipient(address(to), "") else number(to).let { Recipient(it, numbers.getValue(it)) }
        val words = normalize(to).split(' ')
        val matches = if (person != null) listOf(linked(person)) else source.search(to).filter { normalize(it.name).split(' ').containsAll(words) }
        trace.lookup = Lookup("find_contact", matches.joinToString("\n") { it.line() }.ifEmpty { "No contact matches '$to'." })
        require(matches.isNotEmpty()) { "No contact matches '$to'. Ask the user for the ${if (email) "address" else "number"}." }
        val contact = matches.singleOrNull() ?: matches.singleOrNull { normalize(it.name) == normalize(to) }
        requireNotNull(contact) { "Several contacts match '$to':\n${show(matches)}\nAsk the user which one." }
        val addresses = if (email) contact.emails else contact.numbers
        require(addresses.isNotEmpty()) { "${contact.name} has no ${if (email) "email address" else "phone number"}. Ask the user for it." }
        require(addresses.size == 1) { "${usable(contact)}\nAsk the user which ${if (email) "address" else "number"} to use." }
        return Recipient(addresses.first(), contact.name)
    }

    private fun number(raw: String): String {
        val number = requireNotNull(phoneNumber(raw)) { "Give a valid phone number." }
        require(number in numbers) { "Unknown number. Use the contact's name, or ask for the number." }
        return number
    }

    // Reject a guessed address even if it looks like a valid email.
    private fun address(raw: String): String {
        val email = raw.trim()
        require(email.lowercase() in emails) { "Unknown email. Use the contact's name, or ask for the address." }
        return email
    }

    private fun email(args: JsonObject, to: Recipient?): AppAction {
        val body = args.text("body")
        require(body.isNotBlank()) { "Give an email body." }
        val subject = args.find("subject").orEmpty()
        val recipient = if (to == null) "you choose in the app" else "${to.name} ${to.address}".trim()
        return AppAction(AppRequest.Email(to?.address.orEmpty(), subject, body), "Email draft ready. Review it and press Send.",
            details = "To: $recipient\nSubject: $subject\nBody: $body")
    }

    // Signal can't be opened on a chat, so even with a number the user picks it there.
    private fun message(args: JsonObject, to: Recipient?, usual: String): AppAction {
        val number = to?.address
        val text = args.text("text")
        require(text.isNotBlank()) { "Give the message text." }
        val app = args.find("app") ?: usual
        require(app in messagingApps) { "Unknown messaging app." }
        val details = draftDetails(app, number, to?.name.orEmpty(), text)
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
