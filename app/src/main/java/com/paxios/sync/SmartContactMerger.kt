package com.paxios.sync

import android.Manifest
import android.content.ContentProviderOperation
import android.content.ContentResolver
import android.content.pm.PackageManager
import android.provider.ContactsContract
import androidx.core.content.ContextCompat

/**
 * Finds phone-book duplicates by the last ten digits (operator code + subscriber number).
 * It never merges automatically: every group must be explicitly approved by the user.
 *
 * Approved groups are joined using Android AggregationExceptions. Android then presents
 * the linked raw records as one aggregate contact while retaining the source account data.
 */
data class DuplicateContactEntry(
    val contactId: Long,
    val rawContactId: Long,
    val displayName: String,
    val phone: String,
    val phoneKey: String,
    val accountType: String,
    val accountName: String,
    val dataFieldCount: Int = 0
)

data class DuplicateContactGroup(
    val phoneKey: String,
    val entries: List<DuplicateContactEntry>
) {
    val hasDifferentNames: Boolean
        get() = entries.map { normalizeDuplicateName(it.displayName) }.filter { it.isNotBlank() }.distinct().size > 1

    val suggestedEntry: DuplicateContactEntry
        get() = entries.maxByOrNull { entry ->
            (if (entry.displayName.isNotBlank()) 10 else 0) +
                (if (entry.accountType.isBlank()) 4 else 0) +
                entry.phone.length
        } ?: entries.first()
}

class SmartContactMerger(private val resolver: ContentResolver) {

    fun findDuplicateGroups(): List<DuplicateContactGroup> {
        val accountByRawId = mutableMapOf<Long, Pair<String, String>>()
        resolver.query(
            ContactsContract.RawContacts.CONTENT_URI,
            arrayOf(ContactsContract.RawContacts._ID, ContactsContract.RawContacts.ACCOUNT_TYPE, ContactsContract.RawContacts.ACCOUNT_NAME),
            "${ContactsContract.RawContacts.DELETED}=0", null, null
        )?.use { cursor ->
            while (cursor.moveToNext()) {
                accountByRawId[cursor.getLong(0)] =
                    (if (cursor.isNull(1)) "" else cursor.getString(1).orEmpty()) to
                    (if (cursor.isNull(2)) "" else cursor.getString(2).orEmpty())
            }
        }

        val rows = mutableListOf<DuplicateContactEntry>()
        resolver.query(
            ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
            arrayOf(
                ContactsContract.CommonDataKinds.Phone.CONTACT_ID,
                ContactsContract.CommonDataKinds.Phone.RAW_CONTACT_ID,
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                ContactsContract.CommonDataKinds.Phone.NUMBER
            ),
            null, null, null
        )?.use { cursor ->
            val contactCol = cursor.getColumnIndexOrThrow(ContactsContract.CommonDataKinds.Phone.CONTACT_ID)
            val rawCol = cursor.getColumnIndexOrThrow(ContactsContract.CommonDataKinds.Phone.RAW_CONTACT_ID)
            val nameCol = cursor.getColumnIndexOrThrow(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME)
            val numberCol = cursor.getColumnIndexOrThrow(ContactsContract.CommonDataKinds.Phone.NUMBER)
            while (cursor.moveToNext()) {
                val phone = cursor.getString(numberCol).orEmpty()
                val key = phoneMatchKey(phone)
                if (key.isBlank()) continue
                val rawId = cursor.getLong(rawCol)
                val account = accountByRawId[rawId] ?: ("" to "")
                rows.add(
                    DuplicateContactEntry(
                        contactId = cursor.getLong(contactCol),
                        rawContactId = rawId,
                        displayName = cursor.getString(nameCol).orEmpty(),
                        phone = phone,
                        phoneKey = key,
                        accountType = account.first,
                        accountName = account.second
                    )
                )
            }
        }

        val fieldCounts = mutableMapOf<Long, Int>()
        val rawIds = rows.map { it.rawContactId }.distinct()
        rawIds.chunked(800).forEach { chunk ->
            if (chunk.isEmpty()) return@forEach
            val marks = chunk.joinToString(",") { "?" }
            resolver.query(
                ContactsContract.Data.CONTENT_URI,
                arrayOf(ContactsContract.Data.RAW_CONTACT_ID),
                "${ContactsContract.Data.RAW_CONTACT_ID} IN ($marks)",
                chunk.map { it.toString() }.toTypedArray(), null
            )?.use { cursor ->
                while (cursor.moveToNext()) {
                    val rawId = cursor.getLong(0)
                    fieldCounts[rawId] = (fieldCounts[rawId] ?: 0) + 1
                }
            }
        }
        val enrichedRows = rows.map { it.copy(dataFieldCount = fieldCounts[it.rawContactId] ?: 0) }

        return enrichedRows.groupBy { it.phoneKey }
            .mapNotNull { (key, matches) ->
                val distinctContacts = matches.distinctBy { it.contactId }
                if (distinctContacts.size < 2) null
                else DuplicateContactGroup(key, distinctContacts)
            }
            .sortedByDescending { it.entries.size }
    }

    /**
     * Joins all source raw contacts into one visible Android contact.
     * The selected raw contact is marked as the preferred name source.
     * Existing fields from all linked sources remain available on the aggregate card.
     * No source raw contact is deleted.
     */
    fun mergeGroup(group: DuplicateContactGroup, selectedNameContactId: Long): Boolean {
        if (group.entries.size < 2) return false
        val selected = group.entries.firstOrNull { it.contactId == selectedNameContactId } ?: return false
        val rawIds = group.entries.map { it.rawContactId }.distinct()
        if (rawIds.size < 2) return false

        return runCatching {
            val operations = java.util.ArrayList<ContentProviderOperation>()
            rawIds.filter { it != selected.rawContactId }.forEach { rawId ->
                operations.add(
                    ContentProviderOperation.newInsert(ContactsContract.AggregationExceptions.CONTENT_URI)
                        .withValue(ContactsContract.AggregationExceptions.TYPE,
                            ContactsContract.AggregationExceptions.TYPE_KEEP_TOGETHER)
                        .withValue(ContactsContract.AggregationExceptions.RAW_CONTACT_ID1, selected.rawContactId)
                        .withValue(ContactsContract.AggregationExceptions.RAW_CONTACT_ID2, rawId)
                        .build()
                )
            }

            // Prefer the user's chosen display name in the aggregate contact.
            operations.add(
                ContentProviderOperation.newUpdate(ContactsContract.Data.CONTENT_URI)
                    .withSelection(
                        "${ContactsContract.Data.RAW_CONTACT_ID}=? AND ${ContactsContract.Data.MIMETYPE}=?",
                        arrayOf(selected.rawContactId.toString(), ContactsContract.CommonDataKinds.StructuredName.CONTENT_ITEM_TYPE)
                    )
                    .withValue(ContactsContract.Data.IS_SUPER_PRIMARY, 1)
                    .withValue(ContactsContract.Data.IS_PRIMARY, 1)
                    .build()
            )
            resolver.applyBatch(ContactsContract.AUTHORITY, operations)

            // Verify that Android now exposes one aggregate contact ID for all source rows.
            val contactIds = linkedSetOf<Long>()
            val placeholders = rawIds.joinToString(",") { "?" }
            resolver.query(
                ContactsContract.RawContacts.CONTENT_URI,
                arrayOf(ContactsContract.RawContacts.CONTACT_ID),
                "${ContactsContract.RawContacts._ID} IN ($placeholders) AND ${ContactsContract.RawContacts.DELETED}=0",
                rawIds.map { it.toString() }.toTypedArray(),
                null
            )?.use { cursor ->
                while (cursor.moveToNext()) contactIds.add(cursor.getLong(0))
            }
            contactIds.size == 1
        }.getOrDefault(false)
    }

    companion object {
        /** Ignores formatting and country prefix; keeps operator code + seven subscriber digits. */
        fun phoneMatchKey(value: String): String {
            val digits = value.filter { it.isDigit() }
            return if (digits.length >= 10) digits.takeLast(10) else ""
        }
    }
}

private fun phoneMatchKey(value: String): String = SmartContactMerger.phoneMatchKey(value)

private fun normalizeDuplicateName(value: String): String =
    value.lowercase().filter { it.isLetterOrDigit() }
