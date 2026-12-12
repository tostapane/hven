// Where contacts come from: the phone's, or a made-up list for tests.
package io.github.tostapane.hven

import android.content.ContentResolver
import android.content.ContentUris
import android.net.Uri
import android.provider.ContactsContract.CommonDataKinds.Email
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.provider.ContactsContract.Contacts
import android.provider.ContactsContract.Data

// link: Android's lookup URI, which still finds the contact after edits and syncs.
class Contact(val name: String, val link: String) {
    val numbers = linkedSetOf<String>()
    val emails = linkedSetOf<String>()

    // A short, unambiguous result, including contacts missing a phone number or email.
    fun line() = "$name: phone ${numbers.joinToString().ifEmpty { "none" }}, email ${emails.joinToString().ifEmpty { "none" }}"
}

// Only contacts with a number or an email. Throws IllegalArgumentException with a message for the model on failure.
interface ContactSource {
    fun contacts(wanted: (String) -> Boolean): List<Contact>
    fun linked(link: String): Contact? // null if it is gone
}

class PhoneContacts(private val resolver: ContentResolver) : ContactSource {
    override fun contacts(wanted: (String) -> Boolean) = readable { read("", wanted) }

    override fun linked(link: String) = readable {
        Contacts.lookupContact(resolver, Uri.parse(link))?.let { read(" AND ${Data.CONTACT_ID} = ${ContentUris.parseId(it)}") { true } }?.singleOrNull()
    }

    private fun <T> readable(read: () -> T): T = try {
        read()
    } catch (e: RuntimeException) {
        throw IllegalArgumentException("Couldn't read contacts.")
    }

    // Group rows by contact id so two people with the same name stay distinct.
    private fun read(where: String, wanted: (String) -> Boolean): List<Contact> {
        val found = linkedMapOf<Long, Contact>()
        val columns = arrayOf(Data.CONTACT_ID, Data.DISPLAY_NAME_PRIMARY, Data.MIMETYPE, Data.DATA1, Phone.NORMALIZED_NUMBER, Data.LOOKUP_KEY)
        val types = arrayOf(Phone.CONTENT_ITEM_TYPE, Email.CONTENT_ITEM_TYPE)
        resolver.query(Data.CONTENT_URI, columns, "${Data.MIMETYPE} IN (?,?)$where", types, null)!!.use {
            while (it.moveToNext()) {
                val display = it.getString(1)?.replace(Regex("[\\r\\n]+"), " ") ?: continue
                if (!wanted(display)) continue
                val value = it.getString(3) ?: continue
                val contact = found.getOrPut(it.getLong(0)) { Contact(display, Contacts.getLookupUri(it.getLong(0), it.getString(5)).toString()) }
                if (it.getString(2) == Phone.CONTENT_ITEM_TYPE) {
                    val phone = it.getString(4)?.let(::phoneNumber) ?: phoneNumber(value)
                    if (phone != null) contact.numbers += phone
                } else if (emailPattern.matches(value)) contact.emails += value
            }
        }
        return found.values.toList()
    }
}

// The simulator's contacts, and Maria Rossi: once saved as mum she must win over the contact called Mom.
object TestContacts : ContactSource {
    private val people = listOf(
        contact("Mom", "+393331112222"),
        contact("Maria Rossi", "+393401110011", "maria.rossi@example.com"),
        contact("Marco Rossi", "+393475550101", "marco.rossi@example.com"),
        contact("Giulia Bianchi", "+393401234567", "giulia.b@example.com"),
        contact("Giulia Conti", "+4915123456789"),
        contact("Sara Romano", "+447700900123"),
        contact("Luca Ferri", "+14155550132", "luca.ferri@example.com"),
        contact("Anna Greco", "0612345678"),
        contact("Kenji Tanaka", "+819012345678", "kenji.t@example.com"),
    )

    private fun contact(name: String, number: String, email: String? = null) = Contact(name, "test:$name").apply {
        numbers += number
        if (email != null) emails += email
    }

    override fun contacts(wanted: (String) -> Boolean) = people.filter { wanted(it.name) }

    override fun linked(link: String) = people.find { it.link == link }
}
