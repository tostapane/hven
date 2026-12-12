// Look up contacts locally. Only numbers and addresses the user supplied or the lookup
// returned in this chat can become recipients. Messaging apps handle the final Send.
package io.github.tostapane.hven

import android.content.Intent
import android.net.Uri
import android.provider.ContactsContract.Contacts
import android.provider.ContactsContract.Intents.Insert
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive

private const val MAX_SHOWN = 8

private val phonePattern = Regex("""\+?[0-9]{3,15}""")
internal val emailPattern = Regex("""[\w.+%-]+@[\w.-]+\.[a-zA-Z]{2,}""")

// Keep an international prefix, but reject extensions, service codes and arbitrary dial strings.
internal fun phoneNumber(raw: String): String? =
    raw.replace(Regex("""[ ().-]"""), "").takeIf { phonePattern.matches(it) }

class ContactTools(private val phone: ContactSource) {
    private val numbers = mutableMapOf<String, String>()
    private val emails = mutableSetOf<String>()

    // Only this chat's recipients can be reused in a follow-up.
    fun forget() {
        numbers.clear()
        emails.clear()
    }

    // Remember explicit recipients separately from model output and tool results.
    fun rememberUserText(text: String) {
        Regex("""(?<![\w+])\+?\(?[0-9][0-9 ().-]*[0-9](?!\w)""").findAll(text).forEach { match ->
            phoneNumber(match.value)?.let { numbers.putIfAbsent(it, "") }
        }
        emailPattern.findAll(text).forEach { emails.add(it.value.lowercase()) }
    }

    private fun source(preview: Boolean) = if (preview) TestContacts else phone

    // Contacts by name, or the one linked to a saved relationship such as mum. Tests see made-up contacts.
    fun find(query: String, saved: Memory?, preview: Boolean): ToolResult.Finished = try {
        if (saved != null) ToolResult.Success("${saved.key} is ${usable(linked(saved, preview))}")
        else {
            val matches = search(query, preview)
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

    // Contacts with every word in the name, the exact name first.
    fun search(query: String, preview: Boolean): List<Contact> {
        val name = normalize(query)
        require(name.isNotEmpty()) { "Give a contact name." }
        return source(preview).contacts { contact -> name.split(' ').all { it in normalize(contact) } }.sortedBy { normalize(it.name) != name }
    }

    // Never guesses from the saved name: that could be someone else with the same name.
    private fun linked(saved: Memory, preview: Boolean): Contact {
        val link = requireNotNull(saved.link) {
            "'${saved.key}' is saved as ${saved.value}, not linked to a contact. Save it again with remember, so the user picks the contact, or ask for the number."
        }
        return requireNotNull(source(preview).linked(link)) {
            "The contact linked to '${saved.key}' (${saved.value}) is gone or has no number or email. Ask the user who it is now, then save it again with remember."
        }
    }

    // Prepare the action, leaving confirmation, benchmark capture and launch to Tools.
    // messagingApp: the user's saved preference, for a message that doesn't name an app.
    fun prepare(call: ToolCall, messagingApp: String? = null): PhoneIntent {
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
                PhoneIntent(Intent(Intent.ACTION_CALL, Uri.fromParts("tel", phone, null)), "Calling $label.", "Call $label?")
            }
            "add_contact" -> {
                val name = args.text("name").trim()
                require(name.isNotBlank()) { "Give a contact name." }
                val intent = Intent(Intent.ACTION_INSERT, Contacts.CONTENT_URI)
                    .putExtra(Insert.NAME, name).putExtra(Insert.PHONE, requireNotNull(number))
                args["email"]?.let { intent.putExtra(Insert.EMAIL, address(it.jsonPrimitive.content)) }
                PhoneIntent(intent, "Contact form ready for $name. Tap Save to add it.")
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

    // Use mailto so only mail applications handle this draft.
    private fun email(args: JsonObject): PhoneIntent {
        val to = args["to"]?.let { address(it.jsonPrimitive.content) }.orEmpty()
        val subject = args["subject"]?.jsonPrimitive?.content.orEmpty()
        val body = args.text("body")
        require(body.isNotBlank()) { "Give an email body." }
        val uri = Uri.parse("mailto:${Uri.encode(to, "@")}?subject=${Uri.encode(subject)}&body=${Uri.encode(body)}")
        val intent = Intent(Intent.ACTION_SENDTO, uri)
            .putExtra(Intent.EXTRA_SUBJECT, subject).putExtra(Intent.EXTRA_TEXT, body)
        if (to.isNotEmpty()) intent.putExtra(Intent.EXTRA_EMAIL, arrayOf(to))
        return PhoneIntent(intent, "Email draft ready. Review it and press Send.")
    }

    // Pin chat links to the requested app so a browser never receives private draft text.
    private fun message(args: JsonObject, number: String?, usual: String): PhoneIntent {
        val text = args.text("text")
        require(text.isNotBlank()) { "Give the message text." }
        val app = args["app"]?.jsonPrimitive?.content ?: usual
        val details = draftDetails(app, number, number?.let(numbers::getValue).orEmpty(), text)
        if (app == "sms") {
            val intent = Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:${number.orEmpty()}"))
                .putExtra("sms_body", text).putExtra(Intent.EXTRA_TEXT, text)
            return PhoneIntent(intent, "SMS draft ready. Review it and press Send.", details = details)
        }
        val target = when (app) {
            "whatsapp" -> "com.whatsapp"
            "telegram" -> "org.telegram.messenger"
            "signal" -> "org.thoughtcrime.securesms"
            else -> throw IllegalArgumentException("Unknown messaging app.")
        }
        if (number == null || app == "signal") {
            val share = Intent(Intent.ACTION_SEND).setPackage(target).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
            return PhoneIntent(share, "Choose the recipient in $app, then review and press Send.", details = details)
        }
        require(number.startsWith('+')) { "Give the international number with its country code." }
        val digits = number.drop(1)
        val base = if (app == "whatsapp") "https://wa.me/$digits" else "tg://resolve?phone=$digits"
        val uri = Uri.parse(base).buildUpon().appendQueryParameter("text", text).build()
        return PhoneIntent(Intent(Intent.ACTION_VIEW, uri).setPackage(target), "Draft requested in $app. Review it and press Send.", details = details)
    }
}

// What the approval dialog shows. Signal can't be opened on a chat, so even with a number the user picks it there.
internal fun draftDetails(app: String, number: String?, name: String, text: String): String {
    val recipient = if (number == null || app == "signal") "you choose in the app" else "$name $number".trim()
    return "App: $app\nTo: $recipient\nText: $text"
}
