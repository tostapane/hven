// Look up contacts locally. Only numbers and addresses the user supplied or the lookup
// returned in this chat can become recipients. Messaging apps handle the final Send.
package io.github.tostapane.hven

import android.content.ContentResolver
import android.content.Intent
import android.net.Uri
import android.provider.ContactsContract.CommonDataKinds.Email
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.provider.ContactsContract.Contacts
import android.provider.ContactsContract.Data
import android.provider.ContactsContract.Intents.Insert
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive

private val phonePattern = Regex("""\+?[0-9]{3,15}""")
private val emailPattern = Regex("""[\w.+%-]+@[\w.-]+\.[a-zA-Z]{2,}""")

// Keep an international prefix, but reject extensions, service codes and arbitrary dial strings.
internal fun phoneNumber(raw: String): String? =
    raw.replace(Regex("""[ ().-]"""), "").takeIf { phonePattern.matches(it) }

private class Contact(val name: String) {
    val numbers = linkedSetOf<String>()
    val emails = linkedSetOf<String>()

    // A short, unambiguous result, including contacts missing a phone number or email.
    fun line() = "$name: phone ${numbers.joinToString().ifEmpty { "none" }}, email ${emails.joinToString().ifEmpty { "none" }}"
}

class ContactTools(private val resolver: ContentResolver) {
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

    // Group rows by contact id so two people with the same name stay distinct.
    fun find(query: String): ToolResult.Finished {
        val name = normalize(query)
        if (name.isBlank()) return ToolResult.Error("Give a contact name.")
        val words = name.split(' ')
        val matches = mutableMapOf<Long, Contact>()
        val columns = arrayOf(Data.CONTACT_ID, Data.DISPLAY_NAME_PRIMARY, Data.MIMETYPE, Data.DATA1, Phone.NORMALIZED_NUMBER)
        val types = arrayOf(Phone.CONTENT_ITEM_TYPE, Email.CONTENT_ITEM_TYPE)
        try {
            val rows = resolver.query(Data.CONTENT_URI, columns, "${Data.MIMETYPE} IN (?,?)", types, null)
                ?: return ToolResult.Error("Contacts unavailable.")
            rows.use {
                while (it.moveToNext()) {
                    val display = it.getString(1)?.replace(Regex("[\\r\\n]+"), " ") ?: continue
                    val key = normalize(display)
                    if (!words.all { word -> word in key }) continue
                    val value = it.getString(3) ?: continue
                    val contact = matches.getOrPut(it.getLong(0)) { Contact(display) }
                    if (it.getString(2) == Phone.CONTENT_ITEM_TYPE) {
                        val phone = it.getString(4)?.let(::phoneNumber) ?: phoneNumber(value)
                        if (phone != null) contact.numbers += phone
                    } else if (emailPattern.matches(value)) contact.emails += value
                }
            }
        } catch (e: RuntimeException) {
            return ToolResult.Error("Couldn't read contacts.")
        }
        val shown = matches.values.sortedBy { normalize(it.name) != name }.take(8)
        if (shown.isEmpty()) return ToolResult.Success("No contact matches '$query'.")
        for (person in shown) {
            person.numbers.forEach { numbers[it] = person.name }
            person.emails.forEach { emails += it.lowercase() }
        }
        val more = if (matches.size > shown.size) "\nMore matches. Ask for a more specific name." else ""
        return ToolResult.Success(shown.joinToString("\n") { it.line() } + more)
    }

    // Prepare the action, leaving confirmation, benchmark capture and launch to Tools.
    fun prepare(call: ToolCall): PhoneIntent {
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
            "draft_message" -> message(args, number)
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
    private fun message(args: JsonObject, number: String?): PhoneIntent {
        val text = args.text("text")
        require(text.isNotBlank()) { "Give the message text." }
        val app = args["app"]?.jsonPrimitive?.content ?: "sms"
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
