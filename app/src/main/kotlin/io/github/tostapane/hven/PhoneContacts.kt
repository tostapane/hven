// The phone's contacts, through Android's ContactsContract. A contact's link is Android's lookup URI.
package io.github.tostapane.hven

import android.content.ContentResolver
import android.content.ContentUris
import android.net.Uri
import android.provider.ContactsContract.CommonDataKinds.Email
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.provider.ContactsContract.Contacts
import android.provider.ContactsContract.Data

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
