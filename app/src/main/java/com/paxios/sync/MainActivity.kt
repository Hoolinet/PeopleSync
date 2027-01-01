package com.paxios.sync

import android.Manifest
import android.content.ContentValues
import android.content.ContentUris
import android.content.Intent
import android.net.Uri
import android.content.ClipData
import android.content.ClipboardManager
import android.widget.Toast
import android.content.pm.PackageManager
import android.os.Bundle
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.CalendarContract
import android.provider.ContactsContract
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.border
import androidx.compose.foundation.BorderStroke
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val Navy = Color(0xFF173F75)
private val Blue = Color(0xFF2457A6)
private val Pale = Color(0xFFF4F7FC)
private val Muted = Color(0xFF66748A)

data class Birthday(val name: String, val date: LocalDate, val phone: String = "", val alternativeDates: List<LocalDate> = emptyList(), val dateChosen: Boolean = true, val yearKnown: Boolean = true)

private fun birthdayIdentity(item: Birthday): String = if (item.phone.isNotBlank()) item.phone.filter { it.isDigit() } else normalize(item.name)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            PeopleSyncScreen(
                sync = ::syncBirthdays,
                hasPermissions = ::hasPermissions,
                loadPhone = { TelegramCredentialsStore.loadPhone(this) },
                loadPhoneBirthdays = ::loadPhoneBirthdays,
                updateContactBirthday = ::replaceContactBirthday,
                loadCalendarReminderStatuses = ::loadCalendarReminderStatuses,
                updateCalendarBirthday = ::upsertCalendarBirthday,
                savePhone = { phone -> TelegramCredentialsStore.savePhone(this, phone) },
                isRemembered = { TelegramCredentialsStore.isRemembered(this) },
                setRemembered = { value -> TelegramCredentialsStore.setRemembered(this, value) },
                clearCredentials = { TelegramCredentialsStore.clear(this) }
            )
        }
    }


    private fun loadPhoneBirthdays(): List<Birthday> {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) return emptyList()

        data class Candidate(
            val contactId: Long,
            val rawId: Long,
            val rawVersion: Long,
            val dataVersion: Long,
            val isSuperPrimary: Boolean,
            val isPrimary: Boolean,
            val name: String,
            val phone: String,
            val date: LocalDate,
            val yearKnown: Boolean
        )

        // Read every birthday event row from every synced account. Some OEM providers
        // expose birthday rows with a non-standard TYPE but a recognizable label.
        val rawVersions = mutableMapOf<Long, Long>()
        contentResolver.query(
            ContactsContract.RawContacts.CONTENT_URI,
            arrayOf(ContactsContract.RawContacts._ID, ContactsContract.RawContacts.VERSION),
            "${ContactsContract.RawContacts.DELETED}=0", null, null
        )?.use { cursor ->
            val idCol = cursor.getColumnIndexOrThrow(ContactsContract.RawContacts._ID)
            val versionCol = cursor.getColumnIndexOrThrow(ContactsContract.RawContacts.VERSION)
            while (cursor.moveToNext()) rawVersions[cursor.getLong(idCol)] = cursor.getLong(versionCol)
        }

        data class BirthdayRow(val contactId: Long, val rawId: Long, val dataVersion: Long, val isSuperPrimary: Boolean, val isPrimary: Boolean, val rawValue: String, val type: Int, val label: String)
        val birthdayRows = mutableListOf<BirthdayRow>()
        contentResolver.query(
            ContactsContract.Data.CONTENT_URI,
            arrayOf(
                ContactsContract.Data.CONTACT_ID,
                ContactsContract.Data.RAW_CONTACT_ID,
                ContactsContract.Data.DATA_VERSION,
                ContactsContract.Data.IS_SUPER_PRIMARY,
                ContactsContract.Data.IS_PRIMARY,
                ContactsContract.CommonDataKinds.Event.START_DATE,
                ContactsContract.CommonDataKinds.Event.TYPE,
                ContactsContract.CommonDataKinds.Event.LABEL
            ),
            "${ContactsContract.Data.MIMETYPE}=?",
            arrayOf(ContactsContract.CommonDataKinds.Event.CONTENT_ITEM_TYPE),
            null
        )?.use { cursor ->
            val contactCol = cursor.getColumnIndexOrThrow(ContactsContract.Data.CONTACT_ID)
            val rawCol = cursor.getColumnIndexOrThrow(ContactsContract.Data.RAW_CONTACT_ID)
            val versionCol = cursor.getColumnIndexOrThrow(ContactsContract.Data.DATA_VERSION)
            val superPrimaryCol = cursor.getColumnIndexOrThrow(ContactsContract.Data.IS_SUPER_PRIMARY)
            val primaryCol = cursor.getColumnIndexOrThrow(ContactsContract.Data.IS_PRIMARY)
            val dateCol = cursor.getColumnIndexOrThrow(ContactsContract.CommonDataKinds.Event.START_DATE)
            val typeCol = cursor.getColumnIndexOrThrow(ContactsContract.CommonDataKinds.Event.TYPE)
            val labelCol = cursor.getColumnIndexOrThrow(ContactsContract.CommonDataKinds.Event.LABEL)
            while (cursor.moveToNext()) {
                val type = cursor.getInt(typeCol)
                val label = cursor.getString(labelCol).orEmpty()
                val labelKey = normalize(label)
                val isBirthday = type == ContactsContract.CommonDataKinds.Event.TYPE_BIRTHDAY ||
                    labelKey in setOf("birthday", "деньрождения", "деньрожденья", "др")
                if (!isBirthday) continue
                val rawId = cursor.getLong(rawCol)
                // Ignore event rows belonging to deleted raw contacts. Android providers
                // can leave stale Data rows behind after an account/contact merge.
                if (!rawVersions.containsKey(rawId)) continue
                val rawValue = cursor.getString(dateCol).orEmpty()
                if (parseBirthdayDate(rawValue) == null) continue
                birthdayRows.add(BirthdayRow(
                    cursor.getLong(contactCol), rawId, cursor.getLong(versionCol),
                    cursor.getInt(superPrimaryCol) == 1, cursor.getInt(primaryCol) == 1, rawValue, type, label
                ))
            }
        }

        // Resolve names and phone numbers in bulk; per-row nested queries can be slow
        // and can fail intermittently on large Samsung contact databases.
        val contactIds = birthdayRows.map { it.contactId }.distinct()
        val names = mutableMapOf<Long, String>()
        if (contactIds.isNotEmpty()) {
            contentResolver.query(
                ContactsContract.Contacts.CONTENT_URI,
                arrayOf(ContactsContract.Contacts._ID, ContactsContract.Contacts.DISPLAY_NAME),
                null, null, null
            )?.use { cursor ->
                while (cursor.moveToNext()) names[cursor.getLong(0)] = cursor.getString(1).orEmpty()
            }
        }
        val phones = mutableMapOf<Long, String>()
        if (contactIds.isNotEmpty()) {
            contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                arrayOf(ContactsContract.CommonDataKinds.Phone.CONTACT_ID, ContactsContract.CommonDataKinds.Phone.NUMBER),
                null,
                null,
                "${ContactsContract.CommonDataKinds.Phone.IS_PRIMARY} DESC"
            )?.use { cursor ->
                while (cursor.moveToNext()) {
                    val id = cursor.getLong(0)
                    if (phones[id].isNullOrBlank()) phones[id] = cursor.getString(1).orEmpty()
                }
            }
        }

        val candidates = birthdayRows.mapNotNull { row ->
            val date = parseBirthdayDate(row.rawValue) ?: return@mapNotNull null
            val name = names[row.contactId].orEmpty().ifBlank { "Контакт" }
            Candidate(row.contactId, row.rawId, rawVersions[row.rawId] ?: 0L, row.dataVersion,
                row.isSuperPrimary, row.isPrimary, name, phones[row.contactId].orEmpty(), date, birthdayYearKnown(row.rawValue))
        }

        // Merge linked active raw-contact rows only within the same aggregate contact.
        // Deleted provider rows are excluded so stale birthdays cannot override current data.
        // Never merge different people just because they share a phone number or name.
        // First merge linked rows by aggregate contact, then merge duplicated
        // Google/Samsung contact records by normalized mobile number. Phone is the
        // primary identity; name is never used to merge different records.
        val activePerContact = candidates.groupBy { it.contactId }.mapNotNull { (_, rows) ->
            rows.maxWithOrNull(
                compareBy<Candidate> { it.dataVersion }
                    .thenBy { it.rawVersion }
                    .thenBy { it.isSuperPrimary }
                    .thenBy { it.isPrimary }
                    .thenBy { it.rawId }
            )
        }
        val choices = getSharedPreferences("people_sync_duplicate_birthday_choices", MODE_PRIVATE)
        return activePerContact.groupBy { candidate ->
            val digits = candidate.phone.filter { it.isDigit() }
            if (digits.isNotBlank()) "phone:$digits" else "contact:${candidate.contactId}"
        }.values.mapNotNull { rows ->
            val preferred = rows.maxWithOrNull(
                compareBy<Candidate> { it.dataVersion }
                    .thenBy { it.rawVersion }
                    .thenBy { it.isSuperPrimary }
                    .thenBy { it.isPrimary }
                    .thenBy { it.rawId }
            ) ?: return@mapNotNull null
            val dates = rows.map { it.date }.distinct().sorted()
            val phoneKey = preferred.phone.filter { it.isDigit() }
            val saved = if (phoneKey.isNotBlank()) choices.getString(phoneKey, null) else null
            val savedDate = saved?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
            val selectedDate = if (savedDate != null && dates.contains(savedDate)) savedDate else preferred.date
            Birthday(
                preferred.name,
                selectedDate,
                preferred.phone,
                dates,
                dates.size <= 1 || (savedDate != null && dates.contains(savedDate)),
                rows.all { it.yearKnown }
            )
        }.sortedBy { if (it.dateChosen) nextBirthdayDate(it.date) else LocalDate.MAX }
    }

    private fun loadCalendarReminderStatuses(birthdays: List<Birthday>): Map<String, Boolean> {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CALENDAR) != PackageManager.PERMISSION_GRANTED) return emptyMap()
        data class EventRow(val id: Long, val title: String, val description: String, val start: Long, val rule: String, val hasAlarm: Boolean)
        val events = mutableListOf<EventRow>()
        runCatching {
            contentResolver.query(
                CalendarContract.Events.CONTENT_URI,
                arrayOf(CalendarContract.Events._ID, CalendarContract.Events.TITLE, CalendarContract.Events.DESCRIPTION,
                    CalendarContract.Events.DTSTART, CalendarContract.Events.RRULE, CalendarContract.Events.HAS_ALARM),
                "${CalendarContract.Events.DELETED}=0", null, null
            )?.use { cursor ->
                while (cursor.moveToNext()) events.add(EventRow(
                    cursor.getLong(0), cursor.getString(1).orEmpty(), cursor.getString(2).orEmpty(),
                    cursor.getLong(3), cursor.getString(4).orEmpty(), cursor.getInt(5) == 1
                ))
            }
        }
        val reminderEventIds = mutableSetOf<Long>()
        runCatching {
            contentResolver.query(CalendarContract.Reminders.CONTENT_URI,
                arrayOf(CalendarContract.Reminders.EVENT_ID, CalendarContract.Reminders.METHOD), null, null, null)?.use { cursor ->
                while (cursor.moveToNext()) {
                    val method = cursor.getInt(1)
                    if (method == CalendarContract.Reminders.METHOD_ALERT || method == CalendarContract.Reminders.METHOD_DEFAULT) reminderEventIds.add(cursor.getLong(0))
                }
            }
        }
        return birthdays.associate { birthday ->
            val name = normalize(birthday.name)
            val nameTokens = birthday.name.lowercase(Locale.ROOT)
                .split(Regex("[^\\p{L}\\p{N}]+")).filter { it.length >= 2 }.toSet()
            // A contact can have several calendar entries (for example, an all-day
            // birthday plus a timed reminder). Check ALL matching events; do not let
            // an earlier no-alarm event hide a later event that already has an alert.
            val hasReminder = events.any { event ->
                val title = normalize(event.title)
                val ownMarker = event.description.startsWith("PeopleSync:$name:")
                val titleTokens = event.title.lowercase(Locale.ROOT)
                    .split(Regex("[^\\p{L}\\p{N}]+")).filter { it.length >= 2 }.toSet()
                val shared = nameTokens.intersect(titleTokens).size
                val titleMatch = title == name || title == normalize("День рождения: ${birthday.name}") ||
                    (nameTokens.isNotEmpty() && shared >= minOf(2, nameTokens.size) &&
                        shared.toDouble() / nameTokens.size >= 0.6)
                val eventDate = runCatching {
                    java.time.Instant.ofEpochMilli(event.start).atZone(ZoneId.systemDefault()).toLocalDate()
                }.getOrNull()
                val dateMatch = eventDate != null &&
                    eventDate.monthValue == birthday.date.monthValue &&
                    eventDate.dayOfMonth == birthday.date.dayOfMonth
                val isYearly = event.rule.split(";").any { it.equals("FREQ=YEARLY", ignoreCase = true) }
                val hasAlert = reminderEventIds.contains(event.id)
                (ownMarker || titleMatch) && dateMatch && isYearly && hasAlert
            }
            birthdayIdentity(birthday) to hasReminder
        }
    }

    private fun hasPermissions(requireCalendar: Boolean): Boolean {
        val permissions = mutableListOf(Manifest.permission.READ_CONTACTS, Manifest.permission.WRITE_CONTACTS)
        if (requireCalendar) {
            permissions.add(Manifest.permission.READ_CALENDAR)
            permissions.add(Manifest.permission.WRITE_CALENDAR)
        }
        return permissions.all { ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED }
    }

    private fun resolveRawContactIndex(entries: List<Birthday>): Map<String, Long> {
        val wantedPhones = entries.filter { it.phone.isNotBlank() }
            .mapNotNull { birthday -> normalizePhone(birthday.phone).takeIf { it.isNotBlank() } }
            .toSet()
        val contactIdsByPhone = mutableMapOf<String, MutableSet<Long>>()
        if (wantedPhones.isNotEmpty()) {
            contentResolver.query(ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                arrayOf(ContactsContract.CommonDataKinds.Phone.CONTACT_ID, ContactsContract.CommonDataKinds.Phone.NUMBER),
                null, null, null)?.use { cursor ->
                while (cursor.moveToNext()) {
                    val key = normalizePhone(cursor.getString(1).orEmpty())
                    if (key in wantedPhones) contactIdsByPhone.getOrPut(key) { linkedSetOf() }.add(cursor.getLong(0))
                }
            }
        }
        // Matching is strictly phone-number based. Never fall back to a person's name:
        // names are not unique and can silently write a birthday to the wrong contact.
        val contactIds = contactIdsByPhone.values.flatten().toSet()
        if (contactIds.isEmpty()) return emptyMap()
        val ids = contactIds.toList()
        val rawByContact = mutableMapOf<Long, MutableList<Pair<Long, Boolean>>>()
        ids.chunked(800).forEach { chunk ->
            val marks = chunk.joinToString(",") { "?" }
            contentResolver.query(ContactsContract.RawContacts.CONTENT_URI,
                arrayOf(ContactsContract.RawContacts._ID, ContactsContract.RawContacts.CONTACT_ID, ContactsContract.RawContacts.ACCOUNT_TYPE),
                "${ContactsContract.RawContacts.DELETED}=0 AND ${ContactsContract.RawContacts.CONTACT_ID} IN ($marks)",
                chunk.map { it.toString() }.toTypedArray(), null)?.use { cursor ->
                while (cursor.moveToNext()) {
                    val accountType = if (cursor.isNull(2)) "" else cursor.getString(2).orEmpty()
                    rawByContact.getOrPut(cursor.getLong(1)) { mutableListOf() }
                        .add(cursor.getLong(0) to accountType.isBlank())
                }
            }
        }
        val rawIds = rawByContact.values.flatten().map { it.first }
        val birthdayRawIds = mutableSetOf<Long>()
        rawIds.chunked(800).forEach { chunk ->
            if (chunk.isEmpty()) return@forEach
            val marks = chunk.joinToString(",") { "?" }
            contentResolver.query(ContactsContract.Data.CONTENT_URI,
                arrayOf(ContactsContract.Data.RAW_CONTACT_ID, ContactsContract.CommonDataKinds.Event.TYPE,
                    ContactsContract.CommonDataKinds.Event.LABEL),
                "${ContactsContract.Data.MIMETYPE}=? AND ${ContactsContract.Data.RAW_CONTACT_ID} IN ($marks)",
                arrayOf(ContactsContract.CommonDataKinds.Event.CONTENT_ITEM_TYPE) + chunk.map { it.toString() }.toTypedArray(),
                null)?.use { cursor ->
                while (cursor.moveToNext()) {
                    val type = cursor.getInt(1)
                    val label = normalize(cursor.getString(2).orEmpty())
                    if (type == ContactsContract.CommonDataKinds.Event.TYPE_BIRTHDAY ||
                        label in setOf("birthday", "деньрождения", "деньрожденья", "др")) birthdayRawIds.add(cursor.getLong(0))
                }
            }
        }
        fun rawFor(contactSet: Set<Long>): Long? {
            if (contactSet.size != 1) return null
            return rawByContact[contactSet.first()].orEmpty()
                .sortedWith(compareByDescending<Pair<Long, Boolean>> { birthdayRawIds.contains(it.first) }
                    .thenByDescending { it.second })
                .firstOrNull()?.first
        }
        return entries.mapNotNull { item ->
            val phoneMatches = if (item.phone.isNotBlank()) {
                contactIdsByPhone[normalizePhone(item.phone)].orEmpty()
            } else emptySet()
            // Only a unique exact phone match is safe. Duplicate numbers across
            // different aggregate contacts remain unresolved rather than guessed.
            val contactSet = if (item.phone.isNotBlank() && phoneMatches.size == 1) phoneMatches else emptySet()
            rawFor(contactSet)?.let { birthdayIdentity(item) to it }
        }.toMap()
    }

    private fun syncBirthdays(entries: List<Birthday>, createCalendar: Boolean, progress: (Int) -> Unit = {}): String {
        val rawContactIndex = resolveRawContactIndex(entries)
        var contactsAdded = 0
        var contactsSkipped = 0
        var eventsAdded = 0
        var eventsSkipped = 0
        var contactsNotFound = 0
        entries.forEachIndexed { index, birthday ->
            progress(((index + 1) * 100 / entries.size.coerceAtLeast(1)).coerceIn(1, 100))
            val rawId = rawContactIndex[birthdayIdentity(birthday)] ?: findUniqueRawContact(birthday)
            if (rawId == null) {
                contactsNotFound++
            } else {
                if (upsertContactBirthday(rawId, birthday)) contactsAdded++ else contactsSkipped++
                if (createCalendar) {
                    if (saveCalendarBirthday(birthday)) eventsAdded++ else eventsSkipped++
                }
            }
        }
        return "Контакты: добавлено или обновлено $contactsAdded, без изменений $contactsSkipped. Не найдено однозначного совпадения: $contactsNotFound. Календарь: создано $eventsAdded, пропущено $eventsSkipped."
    }

    private fun findUniqueRawContact(birthday: Birthday): Long? {
        // Match the aggregated Android contact first. A single person may have
        // several RAW_CONTACTS rows (Google, device, SIM, messenger accounts);
        // counting those rows as separate people incorrectly rejects valid matches.
        val contactIds = linkedSetOf<Long>()
        // No phone number means no safe identity. Name-only matching is deliberately disabled.
        if (birthday.phone.isBlank()) return null
        val targetPhone = normalizePhone(birthday.phone)
        if (targetPhone.isBlank()) return null
        contentResolver.query(
            ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
            arrayOf(
                ContactsContract.CommonDataKinds.Phone.CONTACT_ID,
                ContactsContract.CommonDataKinds.Phone.NUMBER
            ),
            null, null, null
        )?.use { cursor ->
            val contactCol = cursor.getColumnIndexOrThrow(ContactsContract.CommonDataKinds.Phone.CONTACT_ID)
            val phoneCol = cursor.getColumnIndexOrThrow(ContactsContract.CommonDataKinds.Phone.NUMBER)
            while (cursor.moveToNext()) {
                if (normalizePhone(cursor.getString(phoneCol).orEmpty()) == targetPhone) {
                    contactIds.add(cursor.getLong(contactCol))
                }
            }
        }

        // Phone-only matching: if the final 10 digits map to more than one
        // aggregated contact, refuse to write rather than use a person's name.
        if (contactIds.size != 1) return null
        val contactId = contactIds.first()
        data class WritableRaw(val id: Long, val local: Boolean, val hasBirthday: Boolean)
        val writable = mutableListOf<WritableRaw>()
        contentResolver.query(
            ContactsContract.RawContacts.CONTENT_URI,
            arrayOf(ContactsContract.RawContacts._ID, ContactsContract.RawContacts.ACCOUNT_TYPE),
            "${ContactsContract.RawContacts.CONTACT_ID}=? AND ${ContactsContract.RawContacts.DELETED}=0",
            arrayOf(contactId.toString()), null
        )?.use { cursor ->
            while (cursor.moveToNext()) {
                val accountType = if (cursor.isNull(1)) "" else cursor.getString(1).orEmpty()
                writable.add(WritableRaw(cursor.getLong(0), accountType.isBlank(), false))
            }
        }
        if (writable.isEmpty()) return null
        val rawIds = writable.map { it.id }
        val placeholders = rawIds.joinToString(",") { "?" }
        val birthdayRawIds = mutableSetOf<Long>()
        contentResolver.query(
            ContactsContract.Data.CONTENT_URI,
            arrayOf(ContactsContract.Data.RAW_CONTACT_ID, ContactsContract.CommonDataKinds.Event.TYPE,
                ContactsContract.CommonDataKinds.Event.LABEL),
            "${ContactsContract.Data.MIMETYPE}=? AND ${ContactsContract.Data.RAW_CONTACT_ID} IN ($placeholders)",
            arrayOf(ContactsContract.CommonDataKinds.Event.CONTENT_ITEM_TYPE) + rawIds.map { it.toString() }.toTypedArray(),
            null
        )?.use { cursor ->
            while (cursor.moveToNext()) {
                val type = cursor.getInt(1)
                val label = normalize(cursor.getString(2).orEmpty())
                if (type == ContactsContract.CommonDataKinds.Event.TYPE_BIRTHDAY ||
                    label in setOf("birthday", "деньрождения", "деньрожденья", "др")) {
                    birthdayRawIds.add(cursor.getLong(0))
                }
            }
        }
        // Update the raw row that actually owns the birthday first. Choosing a
        // blank device-local row here used to create a duplicate and leave the
        // original synced birthday (and its old year) untouched.
        return writable.sortedWith(compareByDescending<WritableRaw> { birthdayRawIds.contains(it.id) }
            .thenByDescending { it.local }).firstOrNull()?.id
    }

    private fun normalizePhone(value: String): String {
        // Exactly the same rule as TelegramManager: last 10 digits only
        // (3 operator-code digits + 7 subscriber digits).
        val digits = value.filter { it.isDigit() }
        return if (digits.length >= 10) digits.takeLast(10) else ""
    }

    private fun replaceContactBirthday(birthday: Birthday): Boolean {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_CONTACTS) != PackageManager.PERMISSION_GRANTED) return false
        val rawId = findUniqueRawContact(birthday) ?: return false
        data class BirthdayRow(val id: Long, val rawDate: String)
        fun readBirthdayRows(): List<BirthdayRow> {
            val rows = mutableListOf<BirthdayRow>()
            contentResolver.query(
                ContactsContract.Data.CONTENT_URI,
                arrayOf(ContactsContract.Data._ID, ContactsContract.CommonDataKinds.Event.START_DATE,
                    ContactsContract.CommonDataKinds.Event.TYPE, ContactsContract.CommonDataKinds.Event.LABEL),
                "${ContactsContract.Data.RAW_CONTACT_ID}=? AND ${ContactsContract.Data.MIMETYPE}=?",
                arrayOf(rawId.toString(), ContactsContract.CommonDataKinds.Event.CONTENT_ITEM_TYPE), null
            )?.use { cursor ->
                while (cursor.moveToNext()) {
                    val type = cursor.getInt(2)
                    val label = normalize(cursor.getString(3).orEmpty())
                    if (type == ContactsContract.CommonDataKinds.Event.TYPE_BIRTHDAY ||
                        label in setOf("birthday", "деньрождения", "деньрожденья", "др")) {
                        rows.add(BirthdayRow(cursor.getLong(0), cursor.getString(1).orEmpty()))
                    }
                }
            }
            return rows
        }
        val existingRows = readBirthdayRows()
        val existingDate = existingRows.firstNotNullOfOrNull { parseBirthdayDate(it.rawDate) }
        val storedDate = when {
            birthday.yearKnown -> String.format(Locale.US, "%04d-%02d-%02d",
                birthday.date.year, birthday.date.monthValue, birthday.date.dayOfMonth)
            existingDate != null && existingRows.any { birthdayYearKnown(it.rawDate) } ->
                String.format(Locale.US, "%04d-%02d-%02d", existingDate.year,
                    birthday.date.monthValue, birthday.date.dayOfMonth)
            else -> String.format(Locale.US, "--%02d-%02d", birthday.date.monthValue, birthday.date.dayOfMonth)
        }
        val values = ContentValues().apply {
            put(ContactsContract.CommonDataKinds.Event.START_DATE, storedDate)
        }
        val writeCount = if (existingRows.isNotEmpty()) {
            existingRows.sumOf { row ->
                contentResolver.update(ContactsContract.Data.CONTENT_URI, values,
                    "${ContactsContract.Data._ID}=?", arrayOf(row.id.toString()))
            }
        } else {
            values.put(ContactsContract.Data.RAW_CONTACT_ID, rawId)
            values.put(ContactsContract.Data.MIMETYPE, ContactsContract.CommonDataKinds.Event.CONTENT_ITEM_TYPE)
            values.put(ContactsContract.CommonDataKinds.Event.TYPE, ContactsContract.CommonDataKinds.Event.TYPE_BIRTHDAY)
            if (contentResolver.insert(ContactsContract.Data.CONTENT_URI, values) != null) 1 else 0
        }
        if (writeCount <= 0) return false

        // Verify the provider's persisted value instead of trusting an update count.
        val verified = readBirthdayRows().mapNotNull { parseBirthdayDate(it.rawDate) }
        return verified.any { saved ->
            if (birthday.yearKnown) saved == birthday.date
            else saved.monthValue == birthday.date.monthValue && saved.dayOfMonth == birthday.date.dayOfMonth
        }
    }


    // Explicit user-initiated transfer may update an existing birthday when Telegram
    // now provides a real year. A day/month-only Telegram value never overwrites an
    // existing phonebook birthday or removes its known year.
    private fun upsertContactBirthday(rawId: Long, birthday: Birthday): Boolean {
        data class ExistingBirthdayRow(val id: Long, val type: Int, val label: String)
        val existingRows = mutableListOf<ExistingBirthdayRow>()
        contentResolver.query(ContactsContract.Data.CONTENT_URI,
            arrayOf(ContactsContract.Data._ID, ContactsContract.CommonDataKinds.Event.TYPE,
                ContactsContract.CommonDataKinds.Event.LABEL),
            "${ContactsContract.Data.RAW_CONTACT_ID}=? AND ${ContactsContract.Data.MIMETYPE}=?",
            arrayOf(rawId.toString(), ContactsContract.CommonDataKinds.Event.CONTENT_ITEM_TYPE), null)?.use { cursor ->
            while (cursor.moveToNext()) existingRows.add(ExistingBirthdayRow(
                cursor.getLong(0), cursor.getInt(1), normalize(cursor.getString(2).orEmpty())))
        }
        val birthdayRows = existingRows.filter { row ->
            row.type == ContactsContract.CommonDataKinds.Event.TYPE_BIRTHDAY ||
                row.label in setOf("birthday", "деньрождения", "деньрожденья", "др")
        }
        if (birthdayRows.isNotEmpty()) {
            if (!birthday.yearKnown) return false
            val values = ContentValues().apply {
                put(ContactsContract.CommonDataKinds.Event.START_DATE,
                    String.format(Locale.US, "%04d-%02d-%02d", birthday.date.year, birthday.date.monthValue, birthday.date.dayOfMonth))
            }
            return birthdayRows.sumOf { row ->
                contentResolver.update(ContactsContract.Data.CONTENT_URI, values,
                    "${ContactsContract.Data._ID}=?", arrayOf(row.id.toString()))
            } > 0
        }
        val values = ContentValues().apply {
            put(ContactsContract.Data.RAW_CONTACT_ID, rawId)
            put(ContactsContract.Data.MIMETYPE, ContactsContract.CommonDataKinds.Event.CONTENT_ITEM_TYPE)
            put(ContactsContract.CommonDataKinds.Event.TYPE, ContactsContract.CommonDataKinds.Event.TYPE_BIRTHDAY)
            put(ContactsContract.CommonDataKinds.Event.START_DATE,
                if (birthday.yearKnown) String.format(Locale.US, "%04d-%02d-%02d", birthday.date.year, birthday.date.monthValue, birthday.date.dayOfMonth)
                else String.format(Locale.US, "--%02d-%02d", birthday.date.monthValue, birthday.date.dayOfMonth))
        }
        return contentResolver.insert(ContactsContract.Data.CONTENT_URI, values) != null
    }

    private fun saveContactBirthday(rawId: Long, birthday: Birthday): Boolean {
        val selection = "${ContactsContract.Data.RAW_CONTACT_ID}=? AND ${ContactsContract.Data.MIMETYPE}=? AND ${ContactsContract.CommonDataKinds.Event.TYPE}=?"
        val args = arrayOf(rawId.toString(), ContactsContract.CommonDataKinds.Event.CONTENT_ITEM_TYPE,
            ContactsContract.CommonDataKinds.Event.TYPE_BIRTHDAY.toString())
        contentResolver.query(ContactsContract.Data.CONTENT_URI,
            arrayOf(ContactsContract.Data._ID), selection, args, null)?.use {
            if (it.moveToFirst()) return false
        }
        val values = ContentValues().apply {
            put(ContactsContract.Data.RAW_CONTACT_ID, rawId)
            put(ContactsContract.Data.MIMETYPE, ContactsContract.CommonDataKinds.Event.CONTENT_ITEM_TYPE)
            put(ContactsContract.CommonDataKinds.Event.TYPE, ContactsContract.CommonDataKinds.Event.TYPE_BIRTHDAY)
            put(ContactsContract.CommonDataKinds.Event.START_DATE,
                String.format(Locale.US, "--%02d-%02d", birthday.date.monthValue, birthday.date.dayOfMonth))
        }
        return contentResolver.insert(ContactsContract.Data.CONTENT_URI, values) != null
    }

    private fun saveCalendarBirthday(birthday: Birthday): Boolean = upsertCalendarBirthday(birthday)

    private fun upsertCalendarBirthday(birthday: Birthday): Boolean {
        return runCatching {
            val nameKey = normalize(birthday.name)
            val nameTokens = birthday.name.lowercase(Locale.ROOT).split(Regex("[^\\p{L}\\p{N}]+")).filter { it.length >= 2 }.toSet()
            // Reuse only an annual birthday event. A one-time calendar entry must
            // not be mistaken for a recurring birthday reminder or modified silently.
            data class ExistingEvent(val id: Long, val rule: String, val hasAlarm: Boolean)
            var annualEvent: ExistingEvent? = null
            contentResolver.query(CalendarContract.Events.CONTENT_URI,
                arrayOf(CalendarContract.Events._ID, CalendarContract.Events.TITLE, CalendarContract.Events.DESCRIPTION,
                    CalendarContract.Events.DTSTART, CalendarContract.Events.RRULE, CalendarContract.Events.HAS_ALARM),
                "${CalendarContract.Events.DELETED}=0", null, null)?.use { cursor ->
                while (cursor.moveToNext() && annualEvent == null) {
                    val titleRaw = cursor.getString(1).orEmpty()
                    val title = normalize(titleRaw)
                    val description = cursor.getString(2).orEmpty()
                    val eventStart = cursor.getLong(3)
                    val rule = cursor.getString(4).orEmpty()
                    val eventDate = runCatching { java.time.Instant.ofEpochMilli(eventStart).atZone(ZoneId.systemDefault()).toLocalDate() }.getOrNull()
                    val titleTokens = titleRaw.lowercase(Locale.ROOT).split(Regex("[^\\p{L}\\p{N}]+")).filter { it.length >= 2 }
                    val shared = nameTokens.intersect(titleTokens.toSet()).size
                    val samePerson = description.startsWith("PeopleSync:$nameKey:") ||
                        title == nameKey || title == normalize("День рождения: ${birthday.name}") ||
                        (nameTokens.isNotEmpty() && shared >= minOf(2, nameTokens.size) && shared.toDouble() / nameTokens.size >= 0.6)
                    val sameDate = eventDate != null &&
                        eventDate.monthValue == birthday.date.monthValue &&
                        eventDate.dayOfMonth == birthday.date.dayOfMonth
                    val isYearly = rule.split(";").any { it.equals("FREQ=YEARLY", ignoreCase = true) }
                    if (samePerson && sameDate && isYearly) {
                        annualEvent = ExistingEvent(cursor.getLong(0), rule, cursor.getInt(5) == 1)
                    }
                }
            }
            if (annualEvent != null) {
                val found = annualEvent!!
                val hasReminderRow = contentResolver.query(CalendarContract.Reminders.CONTENT_URI,
                    arrayOf(CalendarContract.Reminders._ID, CalendarContract.Reminders.METHOD),
                    "${CalendarContract.Reminders.EVENT_ID}=?", arrayOf(found.id.toString()), null)?.use { cursor ->
                    var hasAlert = false
                    while (cursor.moveToNext()) {
                        val method = cursor.getInt(1)
                        if (method == CalendarContract.Reminders.METHOD_ALERT || method == CalendarContract.Reminders.METHOD_DEFAULT) hasAlert = true
                    }
                    hasAlert
                } ?: false
                if (hasReminderRow) return@runCatching true
                // HAS_ALARM is only a provider-maintained event flag; it is not proof
                // that a real alert row exists. Insert and verify the reminder row.
                contentResolver.insert(CalendarContract.Reminders.CONTENT_URI, ContentValues().apply {
                    put(CalendarContract.Reminders.EVENT_ID, found.id)
                    put(CalendarContract.Reminders.MINUTES, 0)
                    put(CalendarContract.Reminders.METHOD, CalendarContract.Reminders.METHOD_ALERT)
                })
                val verified = contentResolver.query(
                    CalendarContract.Reminders.CONTENT_URI,
                    arrayOf(CalendarContract.Reminders._ID, CalendarContract.Reminders.METHOD),
                    "${CalendarContract.Reminders.EVENT_ID}=?",
                    arrayOf(found.id.toString()),
                    null
                )?.use { cursor ->
                    var hasAlert = false
                    while (cursor.moveToNext()) {
                        val method = cursor.getInt(1)
                        if (method == CalendarContract.Reminders.METHOD_ALERT || method == CalendarContract.Reminders.METHOD_DEFAULT) hasAlert = true
                    }
                    hasAlert
                } ?: false
                return@runCatching verified
            }
            // No annual reminder exists. Preserve any one-time event and create a
            // separate yearly People Sync reminder instead of changing the user's event.
            // Select a real, visible, writable, synchronizing calendar. Do not
            // blindly use the first provider row: OEMs often expose special
            // Birthdays/holiday calendars before the user's personal calendar.
            data class WritableCalendar(
                val id: Long,
                val displayName: String,
                val accountType: String,
                val syncEvents: Boolean,
                val primary: Boolean,
                val accessLevel: Int
            )
            val writableCalendars = mutableListOf<WritableCalendar>()
            contentResolver.query(
                CalendarContract.Calendars.CONTENT_URI,
                arrayOf(
                    CalendarContract.Calendars._ID,
                    CalendarContract.Calendars.CALENDAR_DISPLAY_NAME,
                    CalendarContract.Calendars.ACCOUNT_TYPE,
                    CalendarContract.Calendars.SYNC_EVENTS,
                    CalendarContract.Calendars.IS_PRIMARY,
                    CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL,
                    CalendarContract.Calendars.VISIBLE
                ),
                "${CalendarContract.Calendars.VISIBLE}=1 AND ${CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL}>=?",
                arrayOf(CalendarContract.Calendars.CAL_ACCESS_CONTRIBUTOR.toString()),
                null
            )?.use { cursor ->
                while (cursor.moveToNext()) {
                    val displayName = cursor.getString(1).orEmpty()
                    if (normalize(displayName).contains("birthday") ||
                        normalize(displayName).contains("деньрожд")) continue
                    writableCalendars.add(WritableCalendar(
                        cursor.getLong(0),
                        displayName,
                        cursor.getString(2).orEmpty(),
                        cursor.getInt(3) == 1,
                        cursor.getInt(4) == 1,
                        cursor.getInt(5)
                    ))
                }
            }
            val selectedCalendar = writableCalendars
                .filter { it.syncEvents && it.accessLevel >= CalendarContract.Calendars.CAL_ACCESS_CONTRIBUTOR }
                .sortedWith(
                    compareByDescending<WritableCalendar> { it.primary }
                        .thenByDescending { it.accountType.contains("google", ignoreCase = true) }
                        .thenByDescending { it.accessLevel }
                )
                .firstOrNull()
                ?: return@runCatching false
            val calendarId = selectedCalendar.id
            val marker = "PeopleSync:" + nameKey + ":" + if (birthday.phone.isNotBlank()) birthday.phone.filter { it.isDigit() } else "contact"
            var date = LocalDate.of(LocalDate.now().year, birthday.date.monthValue, birthday.date.dayOfMonth)
            if (date.isBefore(LocalDate.now())) date = date.plusYears(1)
            val zone = ZoneId.systemDefault()
            val values = ContentValues().apply {
                put(CalendarContract.Events.CALENDAR_ID, calendarId)
                put(CalendarContract.Events.TITLE, "День рождения: ${birthday.name}")
                put(CalendarContract.Events.DESCRIPTION, marker)
                put(CalendarContract.Events.DTSTART, date.atTime(9, 0).atZone(zone).toInstant().toEpochMilli())
                put(CalendarContract.Events.DTEND, date.atTime(10, 0).atZone(zone).toInstant().toEpochMilli())
                put(CalendarContract.Events.ALL_DAY, 0)
                put(CalendarContract.Events.EVENT_TIMEZONE, zone.id)
                put(CalendarContract.Events.RRULE, "FREQ=YEARLY")
            }
            val uri = contentResolver.insert(CalendarContract.Events.CONTENT_URI, values) ?: return@runCatching false
            val eventId = uri.lastPathSegment?.toLongOrNull() ?: return@runCatching false
            contentResolver.insert(CalendarContract.Reminders.CONTENT_URI, ContentValues().apply {
                put(CalendarContract.Reminders.EVENT_ID, eventId)
                put(CalendarContract.Reminders.MINUTES, 0)
                put(CalendarContract.Reminders.METHOD, CalendarContract.Reminders.METHOD_ALERT)
            })
            // Verify both the event and its alert row after provider writes.
            val eventPersisted = contentResolver.query(
                CalendarContract.Events.CONTENT_URI,
                arrayOf(CalendarContract.Events._ID, CalendarContract.Events.CALENDAR_ID),
                "${CalendarContract.Events._ID}=? AND ${CalendarContract.Events.DELETED}=0",
                arrayOf(eventId.toString()),
                null
            )?.use { cursor ->
                cursor.moveToFirst() && cursor.getLong(1) == calendarId
            } ?: false
            if (!eventPersisted) return@runCatching false
            val verified = contentResolver.query(
                CalendarContract.Reminders.CONTENT_URI,
                arrayOf(CalendarContract.Reminders._ID, CalendarContract.Reminders.METHOD),
                "${CalendarContract.Reminders.EVENT_ID}=?",
                arrayOf(eventId.toString()),
                null
            )?.use { cursor ->
                var hasAlert = false
                while (cursor.moveToNext()) {
                    val method = cursor.getInt(1)
                    if (method == CalendarContract.Reminders.METHOD_ALERT || method == CalendarContract.Reminders.METHOD_DEFAULT) hasAlert = true
                }
                hasAlert
            } ?: false

            verified
        }.getOrDefault(false)
    }

}

private fun cancelCalendarBirthdayReminder(contentResolver: android.content.ContentResolver, birthday: Birthday): Boolean {
        return runCatching {
            val nameKey = normalize(birthday.name)
            val nameTokens = birthday.name.lowercase(Locale.ROOT)
                .split(Regex("[^\\p{L}\\p{N}]+")).filter { it.length >= 2 }.toSet()
            data class Match(val id: Long, val description: String)
            val matches = mutableListOf<Match>()
            contentResolver.query(
                CalendarContract.Events.CONTENT_URI,
                arrayOf(CalendarContract.Events._ID, CalendarContract.Events.TITLE,
                    CalendarContract.Events.DESCRIPTION, CalendarContract.Events.DTSTART,
                    CalendarContract.Events.RRULE),
                "${CalendarContract.Events.DELETED}=0", null, null
            )?.use { cursor ->
                while (cursor.moveToNext()) {
                    val titleRaw = cursor.getString(1).orEmpty()
                    val title = normalize(titleRaw)
                    val description = cursor.getString(2).orEmpty()
                    val eventStart = cursor.getLong(3)
                    val rule = cursor.getString(4).orEmpty()
                    val eventDate = runCatching {
                        java.time.Instant.ofEpochMilli(eventStart).atZone(ZoneId.systemDefault()).toLocalDate()
                    }.getOrNull()
                    val titleTokens = titleRaw.lowercase(Locale.ROOT)
                        .split(Regex("[^\\p{L}\\p{N}]+")).filter { it.length >= 2 }.toSet()
                    val shared = nameTokens.intersect(titleTokens).size
                    val samePerson = description.startsWith("PeopleSync:$nameKey:") ||
                        title == nameKey || title == normalize("День рождения: ${birthday.name}") ||
                        (nameTokens.isNotEmpty() && shared >= minOf(2, nameTokens.size) &&
                            shared.toDouble() / nameTokens.size >= 0.6)
                    val sameDate = eventDate != null &&
                        eventDate.monthValue == birthday.date.monthValue &&
                        eventDate.dayOfMonth == birthday.date.dayOfMonth
                    val yearly = rule.split(";").any { it.equals("FREQ=YEARLY", ignoreCase = true) }
                    if (samePerson && sameDate && yearly) matches.add(Match(cursor.getLong(0), description))
                }
            }
            if (matches.isEmpty()) return@runCatching false
            var changed = false
            matches.forEach { event ->
                if (event.description.startsWith("PeopleSync:$nameKey:")) {
                    if (contentResolver.delete(ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, event.id), null, null) > 0) changed = true
                } else {
                    val deleted = contentResolver.delete(
                        CalendarContract.Reminders.CONTENT_URI,
                        "${CalendarContract.Reminders.EVENT_ID}=?",
                        arrayOf(event.id.toString())
                    )
                    contentResolver.update(
                        ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, event.id),
                        ContentValues().apply { put(CalendarContract.Events.HAS_ALARM, 0) },
                        null, null
                    )
                    if (deleted > 0) changed = true
                }
            }
            changed
        }.getOrDefault(false)
    }

/**
 * Reads common birthday representations from Android contacts and imported sources.
 * Ambiguous numeric dates follow the device locale (for example, 3/11 is 3 November
 * in day-first locales and March 11 in month-first locales).
 */
private fun parseBirthdayDate(rawValue: String): LocalDate? {
    val raw = rawValue.trim()
    if (raw.isEmpty()) return null

    fun valid(month: Int, day: Int, year: Int = 2000): LocalDate? =
        try { LocalDate.of(year, month, day) } catch (_: Exception) { null }

    // Android's canonical birthday format: --MM-DD; ISO full date: YYYY-MM-DD.
    Regex("^--?(\\d{1,2})-(\\d{1,2})$").matchEntire(raw)?.let {
        return valid(it.groupValues[1].toInt(), it.groupValues[2].toInt())
    }
    Regex("^(\\d{4})[-/.](\\d{1,2})[-/.](\\d{1,2})$").matchEntire(raw)?.let {
        return valid(it.groupValues[2].toInt(), it.groupValues[3].toInt(), it.groupValues[1].toInt())
    }

    val locale = Locale.getDefault()
    val country = locale.country.uppercase(Locale.ROOT)
    val monthFirst = country in setOf("US", "PH", "BZ", "FM", "PW")
    val firstIsDay = !monthFirst

    // Numeric dates: 3/11, 03.11, 11-03-1990, 1990/11/03, etc.
    val numeric = Regex("^(\\d{1,4})[./\\-](\\d{1,2})(?:[./\\-](\\d{1,4}))?$").matchEntire(raw)
    if (numeric != null) {
        val a = numeric.groupValues[1].toIntOrNull() ?: return null
        val b = numeric.groupValues[2].toIntOrNull() ?: return null
        val c = numeric.groupValues[3].toIntOrNull()
        if (a >= 1000) return valid(b, c ?: return null, a)
        if (c != null) {
            val year = if (c >= 1000) c else 2000
            return if (firstIsDay) valid(b, a, year) else valid(a, b, year)
        }
        return if (firstIsDay) valid(b, a) else valid(a, b)
    }

    // Month names in the device language, Russian, and English.
    val textLocales = listOf(locale, Locale("ru"), Locale.ENGLISH).distinct()
    val patterns = listOf("d MMMM", "d MMMM yyyy", "d MMM", "d MMM yyyy", "MMMM d", "MMMM d yyyy", "MMM d", "MMM d yyyy")
    for (textLocale in textLocales) {
        for (pattern in patterns) {
            try {
                val formatter = DateTimeFormatter.ofPattern(pattern, textLocale)
                    .withResolverStyle(java.time.format.ResolverStyle.SMART)
                val parsed = if (!pattern.contains("yyyy")) {
                    java.time.format.DateTimeFormatterBuilder()
                        .parseCaseInsensitive()
                        .appendPattern(pattern)
                        .parseDefaulting(java.time.temporal.ChronoField.YEAR, 2000)
                        .toFormatter(textLocale)
                        .withResolverStyle(java.time.format.ResolverStyle.SMART)
                        .parse(raw, LocalDate::from)
                } else {
                    LocalDate.parse(raw, formatter)
                }
                return parsed
            } catch (_: Exception) { /* try the next supported representation */ }
        }
    }
    return null
}

private fun birthdayYearKnown(rawValue: String): Boolean {
    val raw = rawValue.trim()
    return Regex("^\\d{4}[-/.]\\d{1,2}[-/.]\\d{1,2}$").matches(raw) ||
        Regex("^\\d{1,2}[-/.]\\d{1,2}[-/.]\\d{4}$").matches(raw) ||
        Regex("\\b\\d{4}\\b").containsMatchIn(raw)
}

private fun normalize(value: String) = value.lowercase(Locale.ROOT).replace(Regex("[^\\p{L}\\p{N}]"), "")

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
private fun PeopleSyncScreen(
    sync: (List<Birthday>, Boolean, (Int) -> Unit) -> String,
    hasPermissions: (Boolean) -> Boolean,
    loadPhone: () -> String,
    loadPhoneBirthdays: () -> List<Birthday>,
    updateContactBirthday: (Birthday) -> Boolean,
    loadCalendarReminderStatuses: (List<Birthday>) -> Map<String, Boolean>,
    updateCalendarBirthday: (Birthday) -> Boolean,
    savePhone: (String) -> Boolean,
    isRemembered: () -> Boolean,
    setRemembered: (Boolean) -> Unit,
    clearCredentials: () -> Unit
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val uiPrefs = remember { context.getSharedPreferences("people_sync_ui", android.content.Context.MODE_PRIVATE) }
    var displayName by remember { mutableStateOf(uiPrefs.getString("display_name", "").orEmpty()) }
    var introStage by remember { mutableStateOf(if (displayName.isBlank()) "splash" else "greeting") }
    var nameDraft by remember { mutableStateOf("") }
    val ballY = remember { Animatable(-0.30f) }
    LaunchedEffect(introStage) {
        when (introStage) {
            "splash" -> {
                // Keep the vector logo fully opaque and static for crisp edges.
                // Only the orange accent dot retains its gentle entrance motion.
                ballY.snapTo(-0.30f)
                ballY.animateTo(
                    0.252f,
                    animationSpec = keyframes {
                        durationMillis = 2750
                        -0.30f at 0 using FastOutSlowInEasing
                        0.252f at 900 using FastOutSlowInEasing
                        0.055f at 1320 using FastOutSlowInEasing
                        0.252f at 1680 using FastOutSlowInEasing
                        0.165f at 1900 using FastOutSlowInEasing
                        0.252f at 2140 using FastOutSlowInEasing
                        0.218f at 2290 using FastOutSlowInEasing
                        0.252f at 2460 using FastOutSlowInEasing
                        0.252f at 2750
                    }
                )
                kotlinx.coroutines.delay(500)
                // Play the lightly accelerated incoming-message sound during the splash transition.
                runCatching {
                    android.media.MediaPlayer.create(context, R.raw.transition_sms)?.apply {
                        setOnCompletionListener { player -> player.release() }
                        start()
                    }
                }
                introStage = "name"
            }
            "greeting" -> {
                kotlinx.coroutines.delay(1900)
                introStage = "app"
            }
        }
    }

    if (introStage != "app") {
        val darkIntro = Color(0xFF081426)
        Surface(modifier = Modifier.fillMaxSize(), color = darkIntro) {
            Box(
                modifier = Modifier.fillMaxSize().padding(28.dp),
                contentAlignment = androidx.compose.ui.Alignment.Center
            ) {
                AnimatedContent(
                    targetState = introStage,
                    transitionSpec = {
                        (slideInHorizontally(
                            initialOffsetX = { fullWidth -> fullWidth },
                            animationSpec = tween(650, easing = FastOutSlowInEasing)
                        ) + fadeIn(animationSpec = tween(500))) togetherWith
                            (slideOutHorizontally(
                                targetOffsetX = { fullWidth -> -fullWidth / 3 },
                                animationSpec = tween(650, easing = FastOutSlowInEasing)
                            ) + fadeOut(animationSpec = tween(400)))
                    },
                    label = "intro-screen-transition"
                ) { stage ->
                when (stage) {
                    "splash" -> {
                        BoxWithConstraints(
                            modifier = Modifier.fillMaxWidth(),
                            contentAlignment = androidx.compose.ui.Alignment.Center
                        ) {
                            val logoWidth = maxWidth * 0.58f
                            Column(horizontalAlignment = androidx.compose.ui.Alignment.CenterHorizontally) {
                                Box(
                                    modifier = Modifier.width(logoWidth).aspectRatio(876f / 408f),
                                    contentAlignment = androidx.compose.ui.Alignment.TopStart
                                ) {
                                    Image(
                                        painter = painterResource(id = R.drawable.hooli_logo_no_dot),
                                        contentDescription = "Hooli",
                                        modifier = Modifier.fillMaxSize(),
                                        contentScale = ContentScale.Fit
                                    )
                                    Canvas(modifier = Modifier.fillMaxSize()) {
                                        val x = size.width * 0.889f
                                        val y = size.height * ballY.value.coerceIn(-0.32f, 0.252f)
                                        drawCircle(
                                            color = Color(0xFFF05B00),
                                            radius = size.minDimension * (33f / 408f),
                                            center = Offset(x, y)
                                        )
                                    }
                                }
                                // The H starts 65/876 into the logo artwork. Align the P in People
                                // to that exact vertical, then center the tagline under People Sync.
                                Column(
                                    modifier = Modifier.offset(x = logoWidth * (65f / 876f)),
                                    horizontalAlignment = androidx.compose.ui.Alignment.CenterHorizontally
                                ) {
                                    Text("People Sync", color = Color.White, fontSize = 30.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 28.dp))
                                    Text("Важные события рядом", color = Color(0xFFB7C7DF), fontSize = 13.sp, letterSpacing = 0.2.sp, modifier = Modifier.padding(top = 7.dp))
                                }
                            }
                        }
                    }
                    "name" -> {
                        Column(
                            modifier = Modifier.fillMaxWidth().offset(y = (-52).dp),
                            horizontalAlignment = androidx.compose.ui.Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center
                        ) {
                            Text("People Sync", color = Color.White, fontSize = 30.sp, fontWeight = FontWeight.Bold)
                            Spacer(Modifier.height(30.dp))
                            Text(
                                "Как удобно к вам обращаться?",
                                color = Color(0xFFDCE7F8),
                                fontSize = 16.sp,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                                softWrap = false,
                                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                                modifier = Modifier.fillMaxWidth()
                            )
                            Spacer(Modifier.height(12.dp))
                            OutlinedTextField(
                                value = nameDraft,
                                onValueChange = { nameDraft = it.take(40) },
                                singleLine = true,
                                placeholder = { Text("Ваше имя") },
                                modifier = Modifier.fillMaxWidth(),
                                colors = OutlinedTextFieldDefaults.colors(
                                    focusedTextColor = Color.White,
                                    unfocusedTextColor = Color.White,
                                    focusedBorderColor = Color(0xFF79A9FF),
                                    unfocusedBorderColor = Color(0xFF536985),
                                    focusedLabelColor = Color(0xFFB7C7DF),
                                    cursorColor = Color(0xFFF05B00)
                                )
                            )
                            Spacer(Modifier.height(18.dp))
                            Button(
                                onClick = {
                                    val clean = nameDraft.trim()
                                    if (clean.isNotBlank()) {
                                        displayName = clean
                                        uiPrefs.edit().putString("display_name", clean).apply()
                                        introStage = "app"
                                    }
                                },
                                enabled = nameDraft.isNotBlank(),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = Color(0xFF3478D4),
                                    contentColor = Color.White,
                                    disabledContainerColor = Color(0xFF31527E),
                                    disabledContentColor = Color(0xFFEAF2FF)
                                ),
                                elevation = ButtonDefaults.buttonElevation(defaultElevation = 5.dp, pressedElevation = 1.dp, disabledElevation = 0.dp),
                                shape = RoundedCornerShape(50),
                                modifier = Modifier.fillMaxWidth().height(54.dp)
                            ) {
                                Text("Продолжить", color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 0.3.sp)
                            }
                        }
                    }
                    "greeting" -> {
                        Column(horizontalAlignment = androidx.compose.ui.Alignment.CenterHorizontally) {
                            Text("People Sync", color = Color.White, fontSize = 30.sp, fontWeight = FontWeight.Bold)
                            Spacer(Modifier.height(28.dp))
                            Text("Добро пожаловать,", color = Color(0xFFB7C7DF), fontSize = 20.sp)
                            Text(displayName, color = Color.White, fontSize = 30.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                }
                }
            }
        }
        return
    }

    val licensePrefs = remember { context.getSharedPreferences("people_sync_license", android.content.Context.MODE_PRIVATE) }
    // Each app release requires a fresh Premium key entry; an update must not silently bypass the access screen.
    var premiumActivated by remember {
        mutableStateOf(
            licensePrefs.getBoolean("premium_activated", false) &&
                licensePrefs.getString("activated_version", "") == BuildConfig.VERSION_NAME
        )
    }
    var licenseScreen by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    var licenseInput by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf("") }
    var licenseError by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf("") }

    if (!premiumActivated) {
        MaterialTheme(colorScheme = lightColorScheme(primary = Blue, background = Pale, surface = Color.White)) {
            Surface(modifier = Modifier.fillMaxSize(), color = Pale) {
                Column(
                    modifier = Modifier.fillMaxSize().padding(horizontal = 28.dp, vertical = 32.dp),
                    horizontalAlignment = androidx.compose.ui.Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    Text("People Sync", color = Navy, fontSize = 30.sp, fontWeight = FontWeight.Bold)
                    Text("Важные события рядом", color = Muted, fontSize = 14.sp, modifier = Modifier.padding(top = 5.dp))
                    Spacer(Modifier.height(34.dp))
                    if (!licenseScreen) {
                        Card(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(22.dp),
                            colors = CardDefaults.cardColors(containerColor = Color.White),
                            elevation = CardDefaults.cardElevation(defaultElevation = 3.dp)
                        ) {
                            Column(Modifier.fillMaxWidth().padding(20.dp), horizontalAlignment = androidx.compose.ui.Alignment.CenterHorizontally) {
                                Text("Бесплатная версия", color = Navy, fontSize = 19.sp, fontWeight = FontWeight.Bold)
                                Text("С рекламой", color = Muted, fontSize = 13.sp, modifier = Modifier.padding(top = 4.dp))
                                Spacer(Modifier.height(14.dp))
                                OutlinedButton(onClick = { }, enabled = false, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(14.dp)) {
                                    Text("Скоро")
                                }
                            }
                        }
                        Spacer(Modifier.height(14.dp))
                        Card(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(22.dp),
                            colors = CardDefaults.cardColors(containerColor = Color.White),
                            border = androidx.compose.foundation.BorderStroke(1.dp, Blue.copy(alpha = 0.55f)),
                            elevation = CardDefaults.cardElevation(defaultElevation = 5.dp)
                        ) {
                            Column(Modifier.fillMaxWidth().padding(20.dp), horizontalAlignment = androidx.compose.ui.Alignment.CenterHorizontally) {
                                Text("PREMIUM", color = Blue, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                                Text("Полный доступ", color = Navy, fontSize = 19.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 5.dp))
                                Text("Без рекламы · По персональному ключу", color = Muted, fontSize = 12.sp, modifier = Modifier.padding(top = 4.dp))
                                Spacer(Modifier.height(14.dp))
                                Button(onClick = {
                                    licenseError = ""
                                    licenseScreen = true
                                }, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(14.dp)) {
                                    Text("Активировать Premium")
                                }
                            }
                        }
                        Spacer(Modifier.height(18.dp))
                        Text("Выберите способ доступа", color = Muted, fontSize = 11.sp)
                    } else {
                        Card(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(22.dp),
                            colors = CardDefaults.cardColors(containerColor = Color.White),
                            elevation = CardDefaults.cardElevation(defaultElevation = 5.dp)
                        ) {
                            Column(Modifier.fillMaxWidth().padding(22.dp), horizontalAlignment = androidx.compose.ui.Alignment.CenterHorizontally) {
                                Text("Активация Premium", color = Navy, fontSize = 21.sp, fontWeight = FontWeight.Bold)
                                Spacer(Modifier.height(12.dp))
                                Text("Введите персональный ключ доступа.", color = Muted, fontSize = 14.sp)
                                Spacer(Modifier.height(16.dp))
                                OutlinedTextField(
                                    value = licenseInput,
                                    onValueChange = { licenseInput = it.uppercase(Locale.ROOT); licenseError = "" },
                                    modifier = Modifier.fillMaxWidth(),
                                    singleLine = true,
                                    textStyle = androidx.compose.ui.text.TextStyle(fontSize = 14.sp),
                                    placeholder = { Text("XXXXX-XXXXX-XXXXX-XXXXX-XXXXX", maxLines = 1, softWrap = false, fontSize = 11.sp) },
                                    visualTransformation = PasswordVisualTransformation(),
                                    shape = RoundedCornerShape(12.dp)
                                )
                                if (licenseError.isNotBlank()) {
                                    Text(licenseError, color = MaterialTheme.colorScheme.error, fontSize = 12.sp, modifier = Modifier.padding(top = 8.dp))
                                }
                                Spacer(Modifier.height(16.dp))
                                Button(
                                    onClick = {
                                        val normalized = licenseInput.trim().uppercase(Locale.ROOT).replace(" ", "")
                                        val digest = java.security.MessageDigest.getInstance("SHA-256")
                                            .digest(normalized.toByteArray(Charsets.UTF_8))
                                            .joinToString("") { "%02x".format(it) }
                                        if (digest == "40f1baff9f1a8665f2bcee73d749178576e4d098e71d0ab202c0e70eca6469b8") {
                                            licensePrefs.edit().putBoolean("premium_activated", true).putString("activated_version", BuildConfig.VERSION_NAME).apply()
                                            premiumActivated = true
                                            licenseScreen = false
                                            licenseInput = ""
                                        } else {
                                            licenseError = "Ключ не распознан. Проверьте ввод."
                                        }
                                    },
                                    modifier = Modifier.fillMaxWidth(),
                                    shape = RoundedCornerShape(12.dp)
                                ) { Text("Активировать") }
                                Spacer(Modifier.height(8.dp))
                                OutlinedButton(
                                    onClick = { licenseScreen = false; licenseInput = ""; licenseError = "" },
                                    modifier = Modifier.fillMaxWidth(),
                                    shape = RoundedCornerShape(12.dp)
                                ) { Text("Назад") }
                            }
                        }
                    }
                }
            }
        }
        return
    }


    var darkTheme by remember { mutableStateOf(uiPrefs.getBoolean("dark_theme", false)) }
    val uiNavy = if (darkTheme) Color(0xFFE7EEFF) else Navy
    val uiBlue = if (darkTheme) Color(0xFF79A9FF) else Blue
    val uiMuted = if (darkTheme) Color(0xFFB2BED2) else Muted
    val uiBackground = if (darkTheme) Color(0xFF0B1220) else Pale
    val uiCard = if (darkTheme) Color(0xFF172338) else Color.White
    val uiDivider = if (darkTheme) Color(0xFF34445D) else Color(0xFFE7ECF3)
    val telegramManager = remember { TelegramManager(context) }
    androidx.compose.runtime.DisposableEffect(telegramManager) {
        onDispose { telegramManager.close() }
    }
    var status by remember { mutableStateOf("Подключите Telegram, затем запустите синхронизацию.") }
    var report by remember { mutableStateOf("") }
    val pendingTransferPrefs = remember { context.getSharedPreferences("people_sync_pending_transfer", android.content.Context.MODE_PRIVATE) }
    var pendingBirthdays by remember { mutableStateOf<List<Birthday>>(emptyList()) }
    var pendingTransferVisible by remember { mutableStateOf(false) }
    var pendingTransferRestored by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        // Load the potentially large saved scan result after the first frame,
        // never parse hundreds of JSON entries during initial composition.
        val restored = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            runCatching {
                val array = JSONArray(pendingTransferPrefs.getString("items", "[]"))
                val birthdays = (0 until array.length()).mapNotNull { index ->
                    val item = array.optJSONObject(index) ?: return@mapNotNull null
                    val date = runCatching { LocalDate.parse(item.optString("date")) }.getOrNull() ?: return@mapNotNull null
                    val alternatives = runCatching {
                        val dates = item.optJSONArray("alternatives") ?: JSONArray()
                        (0 until dates.length()).mapNotNull { i -> runCatching { LocalDate.parse(dates.optString(i)) }.getOrNull() }
                    }.getOrDefault(emptyList())
                    Birthday(item.optString("name"), date, item.optString("phone"), alternatives,
                        item.optBoolean("dateChosen", true), item.optBoolean("yearKnown", true))
                }
                birthdays to pendingTransferPrefs.getBoolean("visible", birthdays.isNotEmpty())
            }.getOrDefault(emptyList<Birthday>() to false)
        }
        pendingBirthdays = restored.first
        pendingTransferVisible = restored.second && restored.first.isNotEmpty()
        pendingTransferRestored = true
    }
    var phoneBirthdays by remember { mutableStateOf<List<Birthday>>(emptyList()) }
    var calendarReminderStatuses by remember { mutableStateOf<Map<String, Boolean>>(emptyMap()) }
    var telegramBirthdayDates by remember { mutableStateOf<Map<String, Birthday>>(emptyMap()) }
    val telegramDecisionPrefs = remember { context.getSharedPreferences("people_sync_telegram_date_decisions", android.content.Context.MODE_PRIVATE) }
    val calendarBulkOfferPrefs = remember { context.getSharedPreferences("people_sync_calendar_bulk_offer", android.content.Context.MODE_PRIVATE) }
    var calendarBulkOfferResolved by remember { mutableStateOf(calendarBulkOfferPrefs.getBoolean("resolved", false)) }
    var acceptedTelegramDates by remember { mutableStateOf(telegramDecisionPrefs.all.mapNotNull { (k, v) -> (v as? String)?.let { date -> runCatching { k to LocalDate.parse(date) }.getOrNull() } }.toMap()) }
    var hasReadCalendarPermission by remember {
        mutableStateOf(ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED)
    }
    var calendarChanges by remember { mutableStateOf<List<Birthday>>(emptyList()) }
    val calendarPendingPrefs = remember { context.getSharedPreferences("people_sync_calendar_pending", android.content.Context.MODE_PRIVATE) }
    val birthdaySnapshotPrefs = remember { context.getSharedPreferences("people_sync_birthday_snapshot", android.content.Context.MODE_PRIVATE) }
    val calendarChangeDismissedPrefs = remember { context.getSharedPreferences("people_sync_calendar_change_dismissed", android.content.Context.MODE_PRIVATE) }

    var pendingCalendarChanges by remember {
        mutableStateOf(run {
            val array = runCatching { JSONArray(calendarPendingPrefs.getString("items", "[]")) }.getOrDefault(JSONArray())
            buildList {
                for (i in 0 until array.length()) {
                    val obj = array.optJSONObject(i) ?: continue
                    val date = runCatching { LocalDate.parse(obj.optString("date")) }.getOrNull() ?: continue
                    add(Birthday(obj.optString("name"), date, obj.optString("phone")))
                }
            }
        })
    }
    var selectedCalendarUpdate by remember { mutableStateOf<Birthday?>(null) }
    var selectedReminderCancellation by remember { mutableStateOf<Birthday?>(null) }
    val calendarActionScope = rememberCoroutineScope()
    var calendarActionInProgress by remember { mutableStateOf(false) }
    var showCalendarChanges by remember { mutableStateOf(false) }
    var calendarUpdatePermissionPending by remember { mutableStateOf(false) }
    var birthdaysImported by remember { mutableStateOf(false) }
    var selectedDateCorrection by remember { mutableStateOf<Pair<Birthday, Birthday>?>(null) }
    var correctingBirthday by remember { mutableStateOf(false) }
    var calendarOfferVisible by remember { mutableStateOf(false) }
    var scanning by remember { mutableStateOf(false) }
    var scanPaused by remember { mutableStateOf(false) }
    var scanStopped by remember { mutableStateOf(false) }
    var stopAfterPause by remember { mutableStateOf(false) }
    var showScanChoiceDialog by remember { mutableStateOf(false) }
    var scanProgress by remember { mutableIntStateOf(0) }
    var scanStartedAt by remember { mutableLongStateOf(0L) }
    var scanProgressText by remember { mutableStateOf("Ожидание запуска…") }
    var importing by remember { mutableStateOf(false) }
    var importProgress by remember { mutableIntStateOf(0) }
    var importStartedAt by remember { mutableLongStateOf(0L) }
    var importResult by remember { mutableStateOf("") }
    LaunchedEffect(pendingBirthdays, birthdaysImported) {
        if (!pendingTransferRestored) return@LaunchedEffect
        val snapshot = pendingBirthdays
        val imported = birthdaysImported
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            val array = JSONArray()
            if (!imported) snapshot.forEach { item ->
                val alternatives = JSONArray().apply { item.alternativeDates.forEach { put(it.toString()) } }
                array.put(JSONObject().put("name", item.name).put("date", item.date.toString())
                    .put("phone", item.phone).put("alternatives", alternatives)
                    .put("dateChosen", item.dateChosen).put("yearKnown", item.yearKnown))
            }
            pendingTransferPrefs.edit().putString("items", array.toString()).apply()
        }
    }
    LaunchedEffect(pendingTransferVisible, pendingTransferRestored) {
        if (!pendingTransferRestored) return@LaunchedEffect
        val visible = pendingTransferVisible
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            pendingTransferPrefs.edit().putBoolean("visible", visible).apply()
        }
    }
    var duplicateGroups by remember { mutableStateOf<List<DuplicateContactGroup>>(emptyList()) }
    var duplicateScanRunning by remember { mutableStateOf(false) }
    var duplicateDialogVisible by remember { mutableStateOf(false) }
    var duplicateSelections by remember { mutableStateOf<Map<String, Long>>(emptyMap()) }
    var duplicateMessage by remember { mutableStateOf<String?>(null) }
    var activePage by remember { mutableStateOf("birthdays") }
    var birthdaySearch by remember { mutableStateOf("") }
    var birthdayRefreshing by remember { mutableStateOf(false) }
    var birthdayRefreshProgress by remember { androidx.compose.runtime.mutableFloatStateOf(0f) }
    var birthdayRefreshStage by remember { mutableIntStateOf(0) }
    LaunchedEffect(birthdayRefreshing, birthdayRefreshStage) {
        while (birthdayRefreshing) {
            val ceiling = if (birthdayRefreshStage == 0) 0.68f else 0.93f
            if (birthdayRefreshProgress < ceiling) {
                birthdayRefreshProgress = (birthdayRefreshProgress + 0.006f).coerceAtMost(ceiling)
            }
            kotlinx.coroutines.delay(90L)
        }
    }
    var birthdayRefreshNotice by remember { mutableStateOf<String?>(null) }
    var greetingPerson by remember { mutableStateOf<Birthday?>(null) }
    var menuExpanded by remember { mutableStateOf(false) }
    val menuPrefs = uiPrefs
    var menuSide by remember { mutableStateOf(menuPrefs.getString("menu_side", "left") ?: "left") }
    // Keystore decryption can be slow on some Samsung devices. Never perform
    // it during composition: render the screen immediately and restore the phone
    // asynchronously after the first frame.
    var telegramPhone by remember { mutableStateOf("+7") }
    var rememberMe by remember { mutableStateOf(isRemembered()) }
    LaunchedEffect(Unit) {
        val savedPhone = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            runCatching { loadPhone() }.getOrDefault("")
        }
        if (savedPhone.isNotBlank() && telegramPhone == "+7") {
            telegramPhone = normalizeRussianPhoneInput(savedPhone)
        }
    }
    var editingCredentials by remember { mutableStateOf(false) }
    var telegramInput by remember { mutableStateOf("") }
    var showTelegramAuthInput by remember { mutableStateOf(false) }
    var telegramConnectionStarted by remember { mutableStateOf(false) }
    var telegramAuthStep by remember { mutableStateOf("idle") }
    var telegramStatus by remember { mutableStateOf("Введите номер телефона и подключите Telegram.") }
    val mainHandler = remember { Handler(Looper.getMainLooper()) }
    var hasReadContactsPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED
        )
    }
    val latestPhoneBirthdays by rememberUpdatedState(phoneBirthdays)
    val latestImporting by rememberUpdatedState(importing)

    // Contact providers can be slow on large Samsung/OEM address books.
    // Never query Contacts or reconcile snapshots on the Android main thread.
    val birthdayRefreshRunning = remember { java.util.concurrent.atomic.AtomicBoolean(false) }
    fun refreshBirthdaysAndDetectChanges(onComplete: ((Boolean) -> Unit)? = null) {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            onComplete?.invoke(false)
            return
        }
        if (!birthdayRefreshRunning.compareAndSet(false, true)) {
            // If a periodic/contact-observer refresh is already running, wait for it
            // and then perform this explicit refresh so its completion can be reported.
            Thread({
                while (birthdayRefreshRunning.get()) {
                    try { Thread.sleep(40L) } catch (_: InterruptedException) { }
                }
                refreshBirthdaysAndDetectChanges(onComplete)
            }, "PeopleSync-refresh-waiter").start()
            return
        }
        val importingAtStart = latestImporting
        val pendingAtStart = pendingCalendarChanges
        Thread({
            try {
                val refreshed = loadPhoneBirthdays()
                val snapshot = birthdaySnapshotPrefs.getString("snapshot", null)
                var changed = emptyList<Birthday>()
                var merged = pendingAtStart
                if (snapshot == null) {
                    val initial = JSONArray()
                    refreshed.forEach { item ->
                        initial.put(JSONObject().put("key", birthdayIdentity(item)).put("date", item.date.toString()))
                    }
                    birthdaySnapshotPrefs.edit().putString("snapshot", initial.toString()).apply()
                } else if (!importingAtStart) {
                    val previous = runCatching { JSONArray(snapshot) }.getOrDefault(JSONArray())
                    val oldDates = mutableMapOf<String, String>()
                    for (i in 0 until previous.length()) {
                        val row = previous.optJSONObject(i) ?: continue
                        oldDates[row.optString("key")] = row.optString("date")
                    }
                    changed = refreshed.filter { item ->
                        val key = birthdayIdentity(item)
                        val oldDate = oldDates[key]
                        val isChanged = oldDate != null && runCatching { LocalDate.parse(oldDate) }.getOrNull()?.let { old ->
                            old.monthValue != item.date.monthValue || old.dayOfMonth != item.date.dayOfMonth
                        } == true
                        isChanged && !calendarChangeDismissedPrefs.getBoolean("\${key}|\${item.date}", false)
                    }
                    if (changed.isNotEmpty()) {
                        merged = pendingAtStart.filterNot { old -> changed.any { birthdayIdentity(it) == birthdayIdentity(old) } } + changed
                        val array = JSONArray()
                        merged.forEach { item -> array.put(JSONObject().put("name", item.name).put("date", item.date.toString()).put("phone", item.phone)) }
                        calendarPendingPrefs.edit().putString("items", array.toString()).apply()
                    }
                    val updated = JSONArray()
                    refreshed.forEach { item ->
                        updated.put(JSONObject().put("key", birthdayIdentity(item)).put("date", item.date.toString()))
                    }
                    birthdaySnapshotPrefs.edit().putString("snapshot", updated.toString()).apply()
                }
                mainHandler.post {
                    phoneBirthdays = refreshed
                    if (changed.isNotEmpty()) {
                        calendarChanges = changed
                        pendingCalendarChanges = merged
                        showCalendarChanges = true
                    }
                    birthdayRefreshRunning.set(false)
                    onComplete?.invoke(true)
                }
            } catch (error: Throwable) {
                android.util.Log.e("PeopleSync", "Phonebook refresh failed", error)
                mainHandler.post {
                    birthdayRefreshRunning.set(false)
                    onComplete?.invoke(false)
                }
            }
        }, "PeopleSync-phonebook-refresh").start()
    }
    // Automatically read once at app start, then react only to actual
    // Contacts provider changes. Debounce provider notifications because one
    // edit can produce several URI notifications.
    val contactRefreshRunnable = remember {
        Runnable { refreshBirthdaysAndDetectChanges() }
    }
    DisposableEffect(context, hasReadContactsPermission) {
        val observer = if (hasReadContactsPermission) object : ContentObserver(mainHandler) {
            override fun onChange(selfChange: Boolean) {
                mainHandler.removeCallbacks(contactRefreshRunnable)
                mainHandler.postDelayed(contactRefreshRunnable, 700L)
            }
        } else null
        observer?.let {
            context.contentResolver.registerContentObserver(ContactsContract.Contacts.CONTENT_URI, true, it)
            context.contentResolver.registerContentObserver(ContactsContract.Data.CONTENT_URI, true, it)
        }
        onDispose {
            observer?.let {
                context.contentResolver.unregisterContentObserver(it)
                mainHandler.removeCallbacks(contactRefreshRunnable)
            }
        }
    }
    var initialPhonebookRefreshDone by remember { mutableStateOf(false) }
    LaunchedEffect(hasReadContactsPermission) {
        if (hasReadContactsPermission && !initialPhonebookRefreshDone) {
            initialPhonebookRefreshDone = true
            refreshBirthdaysAndDetectChanges()
        }
    }
    LaunchedEffect(phoneBirthdays, hasReadCalendarPermission) {
        if (hasReadCalendarPermission) {
            val requestedBirthdays = phoneBirthdays
            val result = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                loadCalendarReminderStatuses(requestedBirthdays)
            }
            if (requestedBirthdays == phoneBirthdays) calendarReminderStatuses = result
        }
    }

    var calendarRefreshGeneration by remember { mutableStateOf(0) }
    fun refreshCalendarReminderStatuses() {
        if (!hasReadCalendarPermission) return
        calendarRefreshGeneration += 1
        val generation = calendarRefreshGeneration
        val requestedBirthdays = phoneBirthdays
        Thread({
            try {
                val result = loadCalendarReminderStatuses(requestedBirthdays)
                mainHandler.post {
                    if (generation == calendarRefreshGeneration && requestedBirthdays == phoneBirthdays) {
                        calendarReminderStatuses = result
                    }
                }
            } catch (error: Throwable) {
                android.util.Log.e("PeopleSync", "Calendar reminder refresh failed", error)
            }
        }, "PeopleSync-calendar-refresh").start()
    }
    // Build the Telegram-vs-phonebook comparison away from the UI thread.
    fun updateTelegramBirthdayDifferences(found: List<Birthday>) {
        Thread({
            val currentPhoneDates = loadPhoneBirthdays().associateBy { birthdayIdentity(it) }
            val differences = found.mapNotNull { telegramItem ->
                val phoneItem = currentPhoneDates[birthdayIdentity(telegramItem)] ?: return@mapNotNull null
                val dayOrMonthDiffers = phoneItem.date.monthValue != telegramItem.date.monthValue ||
                    phoneItem.date.dayOfMonth != telegramItem.date.dayOfMonth
                val knownYearDiffers = telegramItem.yearKnown &&
                    (!phoneItem.yearKnown || phoneItem.date.year != telegramItem.date.year)
                if (dayOrMonthDiffers || knownYearDiffers) {
                    birthdayIdentity(phoneItem) to telegramItem
                } else null
            }.toMap()
            mainHandler.post { telegramBirthdayDates = differences }
        }, "PeopleSync-birthday-compare").start()
    }

    // Do not initialize TDLib during Activity startup. Its native library can
    // terminate the process on some devices when restoring a saved session.
    // The saved phone remains in the field; the user starts Telegram explicitly.
    fun performTelegramScan() {
        if (!telegramManager.isAuthorized()) { telegramStatus = "Сначала подключите Telegram."; return }
        scanning = true
        scanPaused = false
        scanStopped = false
        stopAfterPause = false
        if (pendingBirthdays.isNotEmpty() && !birthdaysImported) pendingTransferVisible = true
        scanStartedAt = System.currentTimeMillis()
        scanProgress = 0
        scanProgressText = "Подготовка…"
        status = "Сканируем телефонную книгу и ищем совпадения в Telegram…"
        telegramManager.scanPhonebook(onResult = { found, message ->
            mainHandler.post {
                scanning = false
                if (stopAfterPause) {
                    stopAfterPause = false
                    scanStopped = true
                    scanPaused = true
                    pendingBirthdays = found
                    pendingTransferVisible = found.isNotEmpty()
                    updateTelegramBirthdayDifferences(found)
                    birthdaysImported = false
                    calendarOfferVisible = false
                    status = "Сканирование остановлено. Результаты сохранены."
                    report = ""
                    return@post
                }
                scanPaused = message.contains("временно ограничил частоту", true)
                if (scanPaused) {
                    scanProgressText = "Пауза: Telegram ограничил частоту запросов."
                } else {
                    scanProgress = 100
                    scanProgressText = "Готово"
                }
                status = message
                pendingBirthdays = found
                pendingTransferVisible = found.isNotEmpty()
                updateTelegramBirthdayDifferences(found)
                birthdaysImported = false
                calendarOfferVisible = false
                report = if (found.isEmpty()) "Найдено дат рождения: 0." else "Найдено дат рождения: ${found.size}. Нажмите кнопку переноса в телефонную книгу."
            }
        }, onProgress = { percent, message ->
            mainHandler.post { scanProgress = percent; scanProgressText = message }
        }, onPaused = { found, message ->
            mainHandler.post {
                scanning = false
                scanPaused = true
                if (stopAfterPause) {
                    stopAfterPause = false
                    scanStopped = true
                    pendingBirthdays = found
                    pendingTransferVisible = found.isNotEmpty()
                    updateTelegramBirthdayDifferences(found)
                    birthdaysImported = false
                    calendarOfferVisible = false
                    status = "Сканирование остановлено. Результаты сохранены."
                    report = ""
                    return@post
                }
                scanProgressText = "Пауза: можно перенести найденные даты или продолжить."
                pendingBirthdays = found
                pendingTransferVisible = found.isNotEmpty()
                updateTelegramBirthdayDifferences(found)
                birthdaysImported = false
                calendarOfferVisible = false
                status = message
                report = "На паузе найдено дат рождения: ${found.size}. Их уже можно перенести."
            }
        })
    }
    val contactsPermissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        hasReadContactsPermission =
            ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED
        if (result[Manifest.permission.READ_CONTACTS] == true && result[Manifest.permission.WRITE_CONTACTS] == true) performTelegramScan()
        else { scanning = false; status = "Для синхронизации нужны разрешения на чтение и запись контактов." }
    }

    val readContactsPermissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        hasReadContactsPermission = granted &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED
        if (hasReadContactsPermission) {
            refreshBirthdaysAndDetectChanges()
            status = "Доступ к телефонной книге разрешён."
        } else {
            status = "Доступ к контактам не предоставлен. Его можно разрешить в настройках приложения."
        }
    }

    val calendarPermissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        hasReadCalendarPermission = ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED
        if (result[Manifest.permission.READ_CALENDAR] == true && result[Manifest.permission.WRITE_CALENDAR] == true) {
            if (calendarUpdatePermissionPending) {
                val target = selectedCalendarUpdate
                if (target != null) {
                    val success = updateCalendarBirthday(target)
                    if (success) {
                        pendingCalendarChanges = pendingCalendarChanges.filterNot { birthdayIdentity(it) == birthdayIdentity(target) }
                        val array = JSONArray()
                        pendingCalendarChanges.forEach { item -> array.put(JSONObject().put("name", item.name).put("date", item.date.toString()).put("phone", item.phone)) }
                        calendarPendingPrefs.edit().putString("items", array.toString()).apply()
                    }
                    if (success) refreshCalendarReminderStatuses()
                    Toast.makeText(context, if (success) "Напоминание добавлено или обновлено." else "Не удалось добавить напоминание.", Toast.LENGTH_LONG).show()
                }
                selectedCalendarUpdate = null
                calendarUpdatePermissionPending = false
            } else {
                report = sync(pendingBirthdays, true) { } + " Напоминания добавлены в календарь."
                calendarBulkOfferResolved = true
                calendarBulkOfferPrefs.edit().putBoolean("resolved", true).apply()
                calendarOfferVisible = false
                refreshCalendarReminderStatuses()
            }
        } else {
            calendarUpdatePermissionPending = false
            status = "Для создания напоминаний нужно разрешить доступ к календарю."
        }
    }
    LaunchedEffect(hasReadContactsPermission) {
        if (!hasReadContactsPermission &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            readContactsPermissionLauncher.launch(Manifest.permission.READ_CONTACTS)
        } else if (hasReadContactsPermission &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CALENDAR) != PackageManager.PERMISSION_GRANTED) {
            calendarPermissionLauncher.launch(arrayOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR))
        }
    }


    MaterialTheme(colorScheme = if (darkTheme) darkColorScheme(primary = uiBlue, background = uiBackground, surface = uiCard, onSurface = uiNavy) else lightColorScheme(primary = uiBlue, background = uiBackground, surface = uiCard, onSurface = uiNavy)) {
        if (showScanChoiceDialog) {
            androidx.compose.ui.window.Dialog(onDismissRequest = { showScanChoiceDialog = false }) {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(28.dp),
                    color = uiCard,
                    shadowElevation = 18.dp,
                    border = BorderStroke(1.dp, if (darkTheme) Color(0xFF344C6B) else Color(0xFFE2EAF4))
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 26.dp),
                        horizontalAlignment = androidx.compose.ui.Alignment.CenterHorizontally
                    ) {
                        Text(
                            "Как продолжить сканирование?",
                            color = uiNavy,
                            fontSize = 23.sp,
                            fontWeight = FontWeight.SemiBold,
                            textAlign = androidx.compose.ui.text.style.TextAlign.Center
                        )
                        Spacer(Modifier.height(14.dp))
                        Text(
                            "Можно продолжить проверку оставшихся контактов или начать полную проверку заново.",
                            color = uiMuted,
                            fontSize = 15.sp,
                            lineHeight = 22.sp,
                            textAlign = androidx.compose.ui.text.style.TextAlign.Center
                        )
                        Spacer(Modifier.height(24.dp))
                        Button(
                            enabled = telegramManager.canResumeScan(),
                            onClick = {
                                showScanChoiceDialog = false
                                scanning = true
                                scanPaused = false
                                scanStopped = false
                                scanStartedAt = System.currentTimeMillis()
                                scanProgressText = "Продолжаем сканирование…"
                                status = "Продолжаем проверку оставшихся контактов…"
                                telegramManager.resumeScan()
                            },
                            modifier = Modifier.fillMaxWidth().height(54.dp),
                            shape = RoundedCornerShape(50),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = uiBlue,
                                contentColor = Color.White,
                                disabledContainerColor = uiBlue.copy(alpha = 0.35f),
                                disabledContentColor = Color.White.copy(alpha = 0.8f)
                            )
                        ) {
                            Text("Продолжить проверку", fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                        }
                        Spacer(Modifier.height(12.dp))
                        OutlinedButton(
                            onClick = {
                                showScanChoiceDialog = false
                                telegramManager.discardPausedScan()
                                telegramManager.resetScanHistory()
                                telegramBirthdayDates = emptyMap()
                                birthdaysImported = false
                                calendarOfferVisible = false
                                scanning = false
                                scanPaused = false
                                scanStopped = false
                                stopAfterPause = false
                                scanProgress = 0
                                scanStartedAt = System.currentTimeMillis()
                                report = "Запускаем полное сканирование всех контактов…"
                                performTelegramScan()
                            },
                            modifier = Modifier.fillMaxWidth().height(54.dp),
                            shape = RoundedCornerShape(50),
                            border = BorderStroke(1.3.dp, uiBlue),
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = uiBlue)
                        ) {
                            Text("Сканировать заново", fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                        }
                        Spacer(Modifier.height(8.dp))
                        TextButton(
                            onClick = { showScanChoiceDialog = false },
                            modifier = Modifier.fillMaxWidth().height(46.dp)
                        ) {
                            Text("Отмена", color = uiMuted, fontSize = 15.sp, fontWeight = FontWeight.Medium)
                        }
                    }
                }
            }
        }
        Scaffold(containerColor = uiBackground, bottomBar = {
            Surface(color = uiBackground, tonalElevation = 0.dp, shadowElevation = 0.dp) {
                Column(Modifier.navigationBarsPadding()) {
                    Surface(
                        modifier = Modifier.fillMaxWidth()
                            .padding(horizontal = 10.dp, vertical = 7.dp)
                            .height(50.dp),
                        shape = RoundedCornerShape(50),
                        color = if (darkTheme) Color(0xFF101D30) else Color(0xFFF9FBFE),
                        border = androidx.compose.foundation.BorderStroke(
                            1.dp,
                            if (darkTheme) Color(0xFF344C6B) else Color(0xFFDCE4ED)
                        ),
                        tonalElevation = 0.dp,
                        shadowElevation = 2.dp
                    ) {
                        BoxWithConstraints(
                            Modifier.fillMaxSize(),
                            contentAlignment = androidx.compose.ui.Alignment.Center
                        ) {
                            val footerWidth = maxWidth
                            val copyrightColor = if (darkTheme) Color(0xFFDCE4F0) else Color(0xFF596273)
                            Row(
                                Modifier.fillMaxWidth().padding(horizontal = 12.dp),
                                verticalAlignment = androidx.compose.ui.Alignment.CenterVertically
                            ) {
                                HooliAuthorLogo(
                                    Modifier.width((footerWidth * 0.15f).coerceIn(42.dp, 58.dp))
                                        .height(25.dp)
                                        .clickable {
                                            try { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://t.me/Vlav90"))) }
                                            catch (_: Exception) { Toast.makeText(context, "Не удалось открыть Telegram.", Toast.LENGTH_SHORT).show() }
                                        },
                                    dark = darkTheme
                                )
                                Spacer(Modifier.width(12.dp))
                                Surface(
                                    modifier = Modifier.width(1.dp).height(27.dp),
                                    color = if (darkTheme) Color(0xFF405A7B) else Color(0xFFD5DEE9),
                                    content = {}
                                )
                                Spacer(Modifier.width(12.dp))
                                Text(
                                    "Все права защищены © 2026–2027",
                                    modifier = Modifier.weight(1f),
                                    color = copyrightColor,
                                    fontSize = (footerWidth.value * 0.022f).coerceIn(8f, 9.5f).sp,
                                    textAlign = androidx.compose.ui.text.style.TextAlign.End,
                                    maxLines = 1,
                                    softWrap = false
                                )
                            }
                        }
                    }
                }
            }
        }) { padding ->
            Box(Modifier.fillMaxSize().padding(padding)) {
            val contentScrollState = rememberScrollState()
            LaunchedEffect(activePage, scanPaused, scanStopped, pendingTransferVisible, pendingBirthdays.size) {
                if (activePage == "sync" && (scanPaused || scanStopped) &&
                    pendingTransferVisible && pendingBirthdays.isNotEmpty() && !birthdaysImported) {
                    kotlinx.coroutines.delay(250)
                    // Jump directly to the actionable transfer card. Avoid a long
                    // scroll animation competing with touch input on large lists.
                    contentScrollState.scrollTo(contentScrollState.maxValue)
                }
            }
            Column(
                Modifier.fillMaxSize()
                    .pointerInput(activePage) {
                        var horizontalDrag = 0f
                        val swipeThreshold = 72.dp.toPx()
                        val pageOrder = listOf("sync", "birthdays", "guide", "settings", "about")
                        detectHorizontalDragGestures(
                            onHorizontalDrag = { change, amount ->
                                horizontalDrag += amount
                                change.consume()
                            },
                            onDragEnd = {
                                val currentIndex = pageOrder.indexOf(activePage)
                                if (currentIndex >= 0 && kotlin.math.abs(horizontalDrag) >= swipeThreshold) {
                                    // Swipe left opens the next section; swipe right returns to the previous one.
                                    val nextIndex = if (horizontalDrag < 0f) currentIndex + 1 else currentIndex - 1
                                    if (nextIndex in pageOrder.indices) activePage = pageOrder[nextIndex]
                                }
                                horizontalDrag = 0f
                            },
                            onDragCancel = { horizontalDrag = 0f }
                        )
                    }
            ) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 14.dp),
                    verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center
                ) {
                    Text("People Sync", color = uiNavy, fontSize = 24.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                    Text("  |  ", color = Color(0xFF9AA2AD), fontSize = 18.sp)
                    Text("Важные события рядом", color = uiMuted, fontSize = 12.sp, maxLines = 1, softWrap = false)
                }
                Column(
                    (if (activePage == "birthdays") Modifier.weight(1f).fillMaxWidth()
                     else Modifier.weight(1f).fillMaxWidth()
                        .verticalScroll(contentScrollState, flingBehavior = androidx.compose.foundation.gestures.ScrollableDefaults.flingBehavior()))
                        .padding(horizontal = 18.dp)
                ) {
                Spacer(Modifier.height(16.dp))
                if (activePage == "settings") {
                    Card(
                        modifier = Modifier.fillMaxWidth().padding(top = 12.dp, bottom = 18.dp),
                        colors = CardDefaults.cardColors(containerColor = uiCard),
                        shape = MaterialTheme.shapes.extraLarge
                    ) {
                        Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                            Text("Настройки", color = uiNavy, fontSize = 23.sp, fontWeight = FontWeight.Bold)
                            Text("Кнопка «Меню»", color = uiNavy, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                            Text("Выберите, с какой стороны экрана расположить кнопку.", color = uiMuted, fontSize = 14.sp)
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                listOf("left" to "Слева", "right" to "Справа").forEach { (side, label) ->
                                    val selected = menuSide == side
                                    OutlinedButton(
                                        onClick = {
                                            menuSide = side
                                            menuPrefs.edit().putString("menu_side", side).apply()
                                        },
                                        modifier = Modifier.weight(1f).height(76.dp),
                                        shape = RoundedCornerShape(18.dp),
                                        border = androidx.compose.foundation.BorderStroke(if (selected) 2.dp else 1.dp, if (selected) uiBlue else uiDivider),
                                        colors = ButtonDefaults.outlinedButtonColors(contentColor = if (selected) uiBlue else uiNavy)
                                    ) {
                                        Column(horizontalAlignment = androidx.compose.ui.Alignment.CenterHorizontally) {
                                            Icon(imageVector = androidx.compose.material.icons.Icons.Default.Menu, contentDescription = null, modifier = Modifier.size(22.dp))
                                            Text(label, color = uiNavy, fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium)
                                        }
                                    }
                                }
                            }
                            Text("Изменение применяется сразу и сохраняется после перезапуска приложения.", color = uiMuted, fontSize = 12.sp)
                            HorizontalDivider(color = uiDivider)
                            Text("Тема оформления", color = uiNavy, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                            Text("Выберите удобную тему интерфейса.", color = uiMuted, fontSize = 14.sp)
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                listOf(false to "Светлая", true to "Тёмная").forEach { (dark, label) ->
                                    val selected = darkTheme == dark
                                    OutlinedButton(
                                        onClick = {
                                            darkTheme = dark
                                            uiPrefs.edit().putBoolean("dark_theme", dark).apply()
                                        },
                                        modifier = Modifier.weight(1f).height(64.dp),
                                        shape = RoundedCornerShape(16.dp),
                                        border = androidx.compose.foundation.BorderStroke(if (selected) 2.dp else 1.dp, if (selected) uiBlue else uiDivider),
                                        colors = ButtonDefaults.outlinedButtonColors(contentColor = uiNavy)
                                    ) { Text((if (dark) "☾  " else "☀  ") + label, color = uiNavy, fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium) }
                                }
                            }
                        }
                    }
                    Card(
                        modifier = Modifier.fillMaxWidth().padding(bottom = 18.dp),
                        colors = CardDefaults.cardColors(containerColor = uiCard),
                        shape = MaterialTheme.shapes.extraLarge
                    ) {
                        Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text("Дубликаты контактов", color = uiNavy, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                            Text("Найти карточки с одинаковыми телефонными номерами. Объединение выполняется только после твоего подтверждения.", color = uiMuted, fontSize = 13.sp)
                            Button(
                                onClick = {
                                    if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED ||
                                        ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
                                        Toast.makeText(context, "Нужно разрешение на чтение и изменение контактов.", Toast.LENGTH_LONG).show()
                                    } else {
                                        duplicateScanRunning = true
                                        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Main).launch {
                                            val groups = withContext(Dispatchers.IO) { SmartContactMerger(context.contentResolver).findDuplicateGroups() }
                                            duplicateGroups = groups
                                            duplicateSelections = groups.associate { group -> group.phoneKey to group.suggestedEntry.contactId }
                                            duplicateScanRunning = false
                                            duplicateDialogVisible = true
                                        }
                                    }
                                },
                                enabled = !duplicateScanRunning,
                                modifier = Modifier.fillMaxWidth()
                            ) { Text(if (duplicateScanRunning) "Проверяем контакты…" else "Найти дубликаты") }
                        }
                    }
                }
                if (duplicateDialogVisible) {
                    AlertDialog(
                        onDismissRequest = { duplicateDialogVisible = false },
                        title = { Text("Проверка дубликатов") },
                        text = {
                            Column(Modifier.fillMaxWidth().heightIn(max = 440.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                if (duplicateGroups.isEmpty()) {
                                    Text("Дубликаты по телефонным номерам не найдены.")
                                } else {
                                    Text("Найдено групп: ${duplicateGroups.size}. Выбери имя для каждой группы. При объединении исходные данные сохраняются в одной карточке.")
                                    duplicateGroups.forEach { group ->
                                        val chosen = duplicateSelections[group.phoneKey] ?: group.suggestedEntry.contactId
                                        Column(Modifier.fillMaxWidth().padding(vertical = 5.dp)) {
                                            Text("Номер •••• ${group.phoneKey.takeLast(4)}", fontWeight = FontWeight.Bold)
                                            group.entries.forEach { entry ->
                                                Row(Modifier.fillMaxWidth().clickable {
                                                    duplicateSelections = duplicateSelections + (group.phoneKey to entry.contactId)
                                                }.padding(vertical = 5.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                                                    RadioButton(
                                                        selected = chosen == entry.contactId,
                                                        onClick = { duplicateSelections = duplicateSelections + (group.phoneKey to entry.contactId) }
                                                    )
                                                    Column(Modifier.weight(1f)) {
                                                        Text(entry.displayName.ifBlank { "Без имени" }, color = uiNavy)
                                                        Text("${entry.phone} • ${entry.accountName.ifBlank { entry.accountType.ifBlank { "Источник не указан" } }}", color = uiMuted, fontSize = 11.sp)
                                                    }
                                                }
                                            }
                                            if (group.hasDifferentNames) {
                                                Text("Имена различаются — выбери, какое оставить.", color = Color(0xFFB26A00), fontSize = 12.sp)
                                            } else {
                                                Text("Номера совпадают, имена одинаковые.", color = uiMuted, fontSize = 12.sp)
                                            }
                                            HorizontalDivider(color = uiDivider)
                                        }
                                    }
                                }
                            }
                        },
                        confirmButton = {
                            TextButton(
                                enabled = duplicateGroups.isNotEmpty(),
                                onClick = {
                                    duplicateDialogVisible = false
                                    duplicateScanRunning = true
                                    kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Main).launch {
                                        val result = withContext(Dispatchers.IO) {
                                            val merger = SmartContactMerger(context.contentResolver)
                                            duplicateGroups.count { group ->
                                                val chosenId = duplicateSelections[group.phoneKey] ?: group.suggestedEntry.contactId
                                                merger.mergeGroup(group, chosenId)
                                            }
                                        }
                                        duplicateScanRunning = false
                                        duplicateMessage = "Объединено групп: $result из ${duplicateGroups.size}. Проверь карточки в приложении «Контакты»."
                                        duplicateGroups = emptyList()
                                    }
                                }
                            ) { Text("Объединить выбранные") }
                        },
                        dismissButton = { TextButton(onClick = { duplicateDialogVisible = false }) { Text("Отмена") } }
                    )
                }
                duplicateMessage?.let { message ->
                    AlertDialog(
                        onDismissRequest = { duplicateMessage = null },
                        title = { Text("Результат объединения") },
                        text = { Text(message) },
                        confirmButton = { TextButton(onClick = { duplicateMessage = null }) { Text("Закрыть") } }
                    )
                }
                if (activePage == "about") {
                    Card(colors = CardDefaults.cardColors(containerColor = uiCard), shape = MaterialTheme.shapes.extraLarge) {
                        Column(Modifier.fillMaxWidth().padding(20.dp), verticalArrangement = Arrangement.spacedBy(18.dp)) {
                            Column(Modifier.fillMaxWidth(), horizontalAlignment = androidx.compose.ui.Alignment.CenterHorizontally) {
                                Text("О приложении", color = uiNavy, fontSize = 24.sp, fontWeight = FontWeight.Bold, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                                Text("People Sync", color = uiBlue, fontSize = 20.sp, fontWeight = FontWeight.Bold, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                            }
                            Card(
                                colors = CardDefaults.cardColors(containerColor = if (darkTheme) Color(0xFF202C2B) else Color(0xFFF0F8F5)),
                                shape = RoundedCornerShape(18.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Column(
                                    Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 20.dp),
                                    horizontalAlignment = androidx.compose.ui.Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(9.dp)
                                ) {
                                    Surface(color = Color(0xFF009B78), shape = RoundedCornerShape(12.dp), modifier = Modifier.size(48.dp)) {
                                        Box(contentAlignment = androidx.compose.ui.Alignment.Center) {
                                            Text("K", color = Color.White, fontSize = 28.sp, fontWeight = FontWeight.Bold)
                                        }
                                    }
                                    Text("Kaspersky", color = uiNavy, fontSize = 17.sp, fontWeight = FontWeight.Bold, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                                    Text("✓  Угроз не обнаружено", color = Color(0xFF15966F), fontSize = 14.sp, fontWeight = FontWeight.SemiBold, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                                    Text("Проверено антивирусом Kaspersky", color = uiMuted, fontSize = 12.sp, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                                }
                            }
                            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(14.dp), horizontalAlignment = androidx.compose.ui.Alignment.CenterHorizontally) {
                                listOf(
                                    "Dev" to "HooliLab © 2026–2027",
                                    "Автор" to "Vladimirov Anton V.",
                                    "Дата выпуска" to "27.12.2026",
                                    "Номер версии" to BuildConfig.VERSION_NAME
                                ).forEach { (label, value) ->
                                    Column(Modifier.fillMaxWidth(), horizontalAlignment = androidx.compose.ui.Alignment.CenterHorizontally) {
                                        Text(label, color = uiMuted, fontSize = 13.sp, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                                        Text(value, color = uiNavy, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                                    }
                                    if (label != "Номер версии") HorizontalDivider(color = uiDivider)
                                }
                            }
                        }
                    }
                }
                if (activePage == "sync") {
                val connected = telegramStatus.startsWith("Telegram подключён")
                Card(colors = CardDefaults.cardColors(containerColor = uiCard)) {
                    if (connected) {
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 13.dp),
                            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically
                        ) {
                            Surface(
                                color = Color(0xFFE7F5E9),
                                shape = MaterialTheme.shapes.extraLarge,
                                modifier = Modifier.size(30.dp)
                            ) {
                                Box(contentAlignment = androidx.compose.ui.Alignment.Center) {
                                    Text("✓", color = Color(0xFF238443), fontWeight = FontWeight.Bold, fontSize = 17.sp)
                                }
                            }
                            Spacer(Modifier.width(10.dp))
                            Column(Modifier.weight(1f)) {
                                Text("Telegram подключён", color = Color(0xFF238443), fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                                if (rememberMe) Text("Вход сохранён на этом устройстве", color = uiMuted, fontSize = 11.sp)
                            }
                        }
                        Button(
                            onClick = {
                                telegramManager.close()
                                telegramInput = ""
                                showTelegramAuthInput = false
                                telegramPhone = "+7"
                                rememberMe = false
                                setRemembered(false)
                                clearCredentials()
                                telegramConnectionStarted = false
                                telegramAuthStep = "idle"
                                telegramStatus = "Подключите свой аккаунт Telegram."
                            },
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp).flowingBorder(RoundedCornerShape(50)),
                            colors = ButtonDefaults.buttonColors(containerColor = Blue, contentColor = Color.White)
                        ) { Text("Отменить подключение") }
                    } else {
                        Column(Modifier.padding(16.dp)) {
                            Text("Подключение Telegram", color = uiNavy, fontWeight = FontWeight.SemiBold)
                            Text("Подключите свой аккаунт Telegram. Ключи приложения уже настроены в People Sync.", color = uiMuted, fontSize = 12.sp)
                            Spacer(Modifier.height(8.dp))
                            OutlinedTextField(value = telegramPhone, onValueChange = { telegramPhone = normalizeRussianPhoneInput(it) }, label = { Text("Код оператора и номер") }, placeholder = { Text("+7 900 123-45-67") }, singleLine = true, keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.Phone), modifier = Modifier.fillMaxWidth())
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        val value = !rememberMe
                                        rememberMe = value
                                        setRemembered(value)
                                        if (!value) clearCredentials()
                                    }
                                    .padding(vertical = 4.dp),
                                verticalAlignment = androidx.compose.ui.Alignment.CenterVertically
                            ) {
                                Checkbox(
                                    checked = rememberMe,
                                    onCheckedChange = null
                                )
                                Text(
                                    "Запомнить меня на этом устройстве",
                                    color = uiNavy,
                                    fontSize = 12.sp,
                                    modifier = Modifier.weight(1f)
                                )
                            }
                            if (!telegramConnectionStarted) {
                                Button(onClick = {
                                    if (telegramPhone.isBlank()) {
                                        telegramStatus = "Введите номер телефона с кодом страны."
                                    } else {
                                        if (rememberMe) {
                                            if (!savePhone(telegramPhone)) {
                                                telegramStatus = "Не удалось безопасно сохранить номер на устройстве."
                                                return@Button
                                            }
                                            setRemembered(true)
                                        }
                                        telegramConnectionStarted = true
                                        telegramAuthStep = "starting"
                                        telegramManager.start(telegramPhone) { message ->
                                            mainHandler.post {
                                                telegramStatus = message
                                                telegramAuthStep = telegramManager.currentAuthStep()
                                            }
                                        }
                                    }
                                }, modifier = Modifier.fillMaxWidth()) { Text("Подключить Telegram") }
                            } else {
                                val connected = telegramManager.isAuthorized() || telegramAuthStep == "ready"
                                Button(
                                    onClick = {
                                        telegramManager.close()
                                        telegramInput = ""
                                        showTelegramAuthInput = false
                                        telegramPhone = "+7"
                                        rememberMe = false
                                        setRemembered(false)
                                        clearCredentials()
                                        telegramConnectionStarted = false
                                        telegramAuthStep = "idle"
                                        telegramStatus = "Подключите свой аккаунт Telegram."
                                    },
                                    modifier = Modifier.fillMaxWidth(),
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = Blue,
                                        contentColor = Color.White
                                    )
                                ) { Text("Отменить подключение") }
                            }
                            val authInputNeeded = telegramConnectionStarted && telegramAuthStep in setOf("code", "password", "email", "email_code")
                            if (authInputNeeded) {
                                val nextSecurityStep = telegramAuthStep == "password"
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        // Keep the animated focus frame around the active
                                        // Telegram credential field for every auth step.
                                        .flowingBorder(RoundedCornerShape(18.dp))
                                        .padding(8.dp)
                                ) {
                                OutlinedTextField(
                                    value = telegramInput,
                                    onValueChange = { telegramInput = it },
                                    label = {
                                        Text(when (telegramAuthStep) {
                                            "password" -> "Облачный пароль Telegram"
                                            "email" -> "Адрес электронной почты"
                                            "email_code" -> "Код из электронной почты"
                                            else -> "Код подтверждения Telegram"
                                        })
                                    },
                                    singleLine = true,
                                    visualTransformation = if (showTelegramAuthInput) VisualTransformation.None else PasswordVisualTransformation(),
                                    trailingIcon = {
                                        TextButton(onClick = { showTelegramAuthInput = !showTelegramAuthInput }) {
                                            Text(if (showTelegramAuthInput) "Скрыть" else "Показать")
                                        }
                                    },
                                    modifier = Modifier.fillMaxWidth()
                                )
                                Button(
                                    onClick = {
                                        telegramManager.submitAuthInput(telegramInput) { message ->
                                            mainHandler.post {
                                                telegramStatus = message
                                                telegramAuthStep = telegramManager.currentAuthStep()
                                            }
                                        }
                                        telegramInput = ""
                                        showTelegramAuthInput = false
                                    },
                                    enabled = telegramInput.isNotBlank(),
                                    modifier = Modifier.fillMaxWidth(),
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = if (telegramInput.isNotBlank()) Blue else Color(0xFFB8BEC8),
                                        disabledContainerColor = Color(0xFFB8BEC8),
                                        contentColor = Color.White,
                                        disabledContentColor = Color.White
                                    )
                                ) {
                                    Text(if (telegramAuthStep == "password") "Ввести облачный ключ" else "Продолжить авторизацию")
                                }
                                Text(
                                    "Коды подтверждения и облачный ключ вводятся только в People Sync и никому не передаются.",
                                    color = uiMuted,
                                    fontSize = 10.sp
                                )
                                }
                            }
                            Text(telegramStatus, color = if (telegramStatus.contains("неверн", true) || telegramStatus.contains("ошиб", true) || telegramStatus.contains("истёк", true) || telegramStatus.contains("не принял", true) || telegramStatus.contains("ограничил", true) || telegramStatus.contains("Too Many Requests", true)) Color(0xFFD32F2F) else uiMuted, fontSize = 11.sp)
                        }
                    }
                }
                Spacer(Modifier.height(16.dp))
                Card(colors = CardDefaults.cardColors(containerColor = uiCard)) {
                    Column(Modifier.fillMaxWidth().padding(16.dp)) {
                        Text("Автоматическая синхронизация", color = uiNavy, fontWeight = FontWeight.SemiBold)
                        Text("People Sync проверит номера в телефонной книге, сравнит их с контактами Telegram и перенесёт доступные даты рождения в соответствующие контакты.", color = uiMuted, fontSize = 13.sp)
                        Spacer(Modifier.height(12.dp))
                        Button(
                            enabled = !importing && !stopAfterPause,
                            onClick = {
                                when {
                                    scanning -> {
                                        telegramManager.pauseScan()
                                        scanProgressText = "Ожидаем завершения текущих запросов Telegram…"
                                    }
                                    scanPaused && !scanStopped && telegramManager.canResumeScan() -> {
                                        if (pendingBirthdays.isNotEmpty() && !birthdaysImported) pendingTransferVisible = true
                                        scanning = true
                                        scanPaused = false
                                        scanProgressText = "Продолжаем сканирование…"
                                        telegramManager.resumeScan()
                                    }
                                    scanStopped -> showScanChoiceDialog = true
                                    scanPaused -> showScanChoiceDialog = true
                                    else -> {
                                        val permissions = arrayOf(Manifest.permission.READ_CONTACTS, Manifest.permission.WRITE_CONTACTS)
                                        if (permissions.all { ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED }) performTelegramScan()
                                        else contactsPermissionLauncher.launch(permissions)
                                    }
                                }
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                when {
                                    scanning -> "Пауза"
                                    scanPaused && !scanStopped -> "Продолжить"
                                    else -> "Сканировать контакты"
                                }
                            )
                        }
                        if ((scanning || scanPaused) && !scanStopped) {
                            OutlinedButton(
                                enabled = !stopAfterPause,
                                onClick = {
                                    if (scanning) {
                                        stopAfterPause = true
                                        telegramManager.pauseScan()
                                        scanProgressText = "Ожидаем завершения текущих запросов Telegram перед остановкой…"
                                    } else {
                                        scanStopped = true
                                        status = "Сканирование остановлено. Результаты сохранены."
                                        report = ""
                                    }
                                },
                                modifier = Modifier.fillMaxWidth()
                            ) { Text(if (stopAfterPause) "Останавливаем…" else "Стоп") }
                        }
                        if ((scanning || scanPaused) && !scanStopped) {
                            val checkedMatch = Regex("Проверено (\\d+) из (\\d+)").find(scanProgressText)
                            val checkedNow = checkedMatch?.groupValues?.getOrNull(1)?.toIntOrNull()
                            val checkedTotal = checkedMatch?.groupValues?.getOrNull(2)?.toIntOrNull()
                            val pausedNow = scanPaused || scanProgressText.contains("Пауза", true) || scanProgressText.contains("снизить частоту", true)
                            val scanElapsed = (System.currentTimeMillis() - scanStartedAt).coerceAtLeast(1L)
                            val scanEta = when {
                                pausedNow -> "Сканирование приостановлено"
                                checkedNow != null && checkedTotal != null && checkedNow > 0 && checkedTotal >= checkedNow ->
                                    "Осталось примерно " + formatDuration(scanElapsed * (checkedTotal - checkedNow) / checkedNow)
                                else -> "Рассчитываем время…"
                            }
                            Text(if (pausedNow) "Сканирование приостановлено" else "Сканирование контактов…", color = uiNavy, fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
                            BlueSegmentedProgressBar(progress = scanProgress, animated = !pausedNow, modifier = Modifier.padding(top = 10.dp))
                            Text(if (checkedNow != null && checkedTotal != null) "Проверено $checkedNow из $checkedTotal · $scanProgress%" else "$scanProgress% · $scanProgressText", color = uiBlue, fontSize = 12.sp, modifier = Modifier.padding(top = 8.dp))
                            Text(scanEta, color = uiMuted, fontSize = 12.sp, modifier = Modifier.padding(top = 3.dp))
                        }
                        if (!scanStopped && status.isNotBlank()) Text(status, color = uiMuted, fontSize = 12.sp, modifier = Modifier.padding(top = 10.dp))
                        if (!scanStopped && report.isNotBlank()) Text(report, color = uiNavy, fontSize = 13.sp, modifier = Modifier.padding(top = 8.dp))
                        if (pendingTransferVisible && pendingBirthdays.isNotEmpty() && !birthdaysImported) {
                            Surface(
                                modifier = Modifier.fillMaxWidth().padding(top = 14.dp),
                                shape = RoundedCornerShape(20.dp),
                                color = if (darkTheme) Color(0xFF172A43) else Color(0xFFF0F5FB),
                                border = BorderStroke(1.dp, if (darkTheme) Color(0xFF36577F) else Color(0xFFD8E3F0))
                            ) {
                                Column(Modifier.fillMaxWidth().padding(14.dp), horizontalAlignment = androidx.compose.ui.Alignment.CenterHorizontally) {
                                    Text("Найденные даты ещё не перенесены", color = uiNavy, fontWeight = FontWeight.SemiBold, fontSize = 14.sp, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                                    Text("Найдено дат рождения: ${pendingBirthdays.size}", color = uiMuted, fontSize = 13.sp, modifier = Modifier.padding(top = 4.dp), textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                                    Button(
                                        enabled = !importing,
                                        onClick = {
                                            importing = true; importProgress = 0; importStartedAt = System.currentTimeMillis(); importResult = ""
                                            Thread {
                                                var lastShownProgress = -1
                                                val resultText = sync(pendingBirthdays, false) { value ->
                                                    if (value == 100 || value >= lastShownProgress + 2) {
                                                        lastShownProgress = value
                                                        mainHandler.post { importProgress = value }
                                                    }
                                                }
                                                mainHandler.post {
                                                    importing = false; importProgress = 100; birthdaysImported = true
                                                    pendingTransferVisible = false
                                                    calendarOfferVisible = !calendarBulkOfferResolved && pendingBirthdays.isNotEmpty()
                                                    refreshBirthdaysAndDetectChanges()
                                                    importResult = resultText; report = "Перенос завершён. " + resultText
                                                }
                                            }.start()
                                        },
                                        modifier = Modifier.fillMaxWidth().padding(top = 10.dp).height(48.dp),
                                        shape = RoundedCornerShape(50),
                                        colors = ButtonDefaults.buttonColors(containerColor = uiBlue, contentColor = Color.White)
                                    ) { Text(if (importing) "Перенос · $importProgress%" else "Перенести найденные даты", fontWeight = FontWeight.SemiBold) }
                                    TextButton(
                                        enabled = !importing,
                                        onClick = {
                                            // Dismiss immediately; persistence runs asynchronously.
                                            pendingTransferVisible = false
                                        },
                                        modifier = Modifier.fillMaxWidth().height(40.dp)
                                    ) { Text("Отмена", color = uiMuted, fontWeight = FontWeight.Medium) }
                                }
                            }
                        }
if (importing || birthdaysImported) {
    Text(if (importing) "Перенос дат рождения…" else "Перенос завершён", color = uiNavy, fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
    BlueSegmentedProgressBar(progress = importProgress, animated = importing, modifier = Modifier.padding(top = 10.dp))
    val checked = (pendingBirthdays.size * importProgress / 100).coerceIn(0, pendingBirthdays.size)
    val elapsedMs = (System.currentTimeMillis() - importStartedAt).coerceAtLeast(1L)
    val remainingMs = if (importProgress > 0 && importing) elapsedMs * (100 - importProgress) / importProgress else 0L
    val etaText = if (!importing) "Готово" else if (importProgress == 0) "Рассчитываем время…" else "Осталось примерно " + formatDuration(remainingMs)
    Text("$importProgress% · Перенесено $checked из ${pendingBirthdays.size}", color = uiBlue, fontSize = 12.sp, modifier = Modifier.padding(top = 8.dp))
    Text(etaText, color = uiMuted, fontSize = 12.sp, modifier = Modifier.padding(top = 3.dp))
}
if (importResult.isNotBlank()) Text(importResult, color = uiNavy, fontSize = 12.sp)
var dateCorrections by remember { mutableStateOf(emptyList<Pair<Birthday, Birthday>>()) }
LaunchedEffect(birthdaysImported, pendingBirthdays, phoneBirthdays) {
    dateCorrections = emptyList()
    if (!birthdaysImported || pendingBirthdays.isEmpty() || phoneBirthdays.isEmpty()) {
        return@LaunchedEffect
    }
    // Phone-number parsing is CPU-intensive. Do it off the UI thread and only
    // once per contact; the previous nested filters reparsed the same numbers
    // O(n²) times during every Compose recomposition, causing repeated ANRs.
    val calculatedCorrections = withContext(Dispatchers.Default) {
        val util = com.google.i18n.phonenumbers.PhoneNumberUtil.getInstance()
        val region = Locale.getDefault().country.ifBlank { "RU" }
        fun correctionPhoneKey(value: String): String = try {
            val parsed = util.parse(value, region)
            if (util.isValidNumber(parsed)) {
                util.format(parsed, com.google.i18n.phonenumbers.PhoneNumberUtil.PhoneNumberFormat.E164)
            } else ""
        } catch (_: Exception) {
            ""
        }

        val telegramByPhone = pendingBirthdays.mapNotNull { item ->
            correctionPhoneKey(item.phone).takeIf { it.isNotBlank() }?.let { it to item }
        }.groupBy({ it.first }, { it.second })
        val phoneByPhone = phoneBirthdays.mapNotNull { item ->
            correctionPhoneKey(item.phone).takeIf { it.isNotBlank() }?.let { it to item }
        }.groupBy({ it.first }, { it.second })

        telegramByPhone.mapNotNull { (key, telegramMatches) ->
            // Ambiguous duplicate numbers must never produce an automatic correction.
            if (telegramMatches.size != 1) return@mapNotNull null
            val phoneMatches = phoneByPhone[key] ?: return@mapNotNull null
            if (phoneMatches.size != 1) return@mapNotNull null
            val telegramItem = telegramMatches.single()
            val phoneItem = phoneMatches.single()
            if (phoneItem.date.monthValue == telegramItem.date.monthValue &&
                phoneItem.date.dayOfMonth == telegramItem.date.dayOfMonth
            ) null else phoneItem to telegramItem
        }
    }
    dateCorrections = calculatedCorrections
}
if (birthdaysImported && dateCorrections.isNotEmpty()) {
    Text("Найдены даты, отличающиеся от телефонной книги: ${dateCorrections.size}", color = uiNavy, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 14.dp))
    Text("Проверь каждое расхождение. Исправление меняет дату в контакте только после подтверждения.", color = uiMuted, fontSize = 12.sp)
    dateCorrections.forEach { (phoneItem, telegramItem) ->
        Card(modifier = Modifier.fillMaxWidth().padding(top = 8.dp), colors = CardDefaults.cardColors(containerColor = uiCard), shape = RoundedCornerShape(14.dp)) {
            Column(Modifier.fillMaxWidth().padding(12.dp)) {
                Text(phoneItem.name, color = uiNavy, fontWeight = FontWeight.SemiBold)
                Text("В телефонной книге: " + phoneItem.date.format(DateTimeFormatter.ofPattern(if (phoneItem.yearKnown) "d MMMM yyyy" else "d MMMM", Locale("ru"))), color = uiMuted, fontSize = 12.sp)
                Text("В Telegram: " + telegramItem.date.format(DateTimeFormatter.ofPattern("d MMMM", Locale("ru"))), color = uiBlue, fontSize = 12.sp)
                TextButton(onClick = { selectedDateCorrection = phoneItem to telegramItem }, enabled = !correctingBirthday) { Text("Исправить дату") }
            }
        }
    }
}
                        if (calendarOfferVisible && birthdaysImported) {
                            Text("Создать ежегодные напоминания в календаре для найденных дней рождения?", color = uiNavy, fontSize = 13.sp, modifier = Modifier.padding(top = 12.dp))
                            Button(onClick = {
                                val permissions = arrayOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR)
                                if (permissions.all { ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED }) {
                                    report = sync(pendingBirthdays, true) { } + " Напоминания добавлены в календарь."
                                    calendarBulkOfferResolved = true
                                    calendarBulkOfferPrefs.edit().putBoolean("resolved", true).apply()
                                    calendarOfferVisible = false
                                    refreshCalendarReminderStatuses()
                                } else {
                                    calendarPermissionLauncher.launch(permissions)
                                }
                            }, modifier = Modifier.fillMaxWidth()) { Text("Добавить напоминания для всех") }
                            TextButton(onClick = {
                                calendarBulkOfferResolved = true
                                calendarBulkOfferPrefs.edit().putBoolean("resolved", true).apply()
                                calendarOfferVisible = false
                            }, modifier = Modifier.fillMaxWidth()) { Text("Отказаться") }
                        }
                    }
                }
                } else if (activePage == "guide") {
                    Card(colors = CardDefaults.cardColors(containerColor = uiCard)) {
                        Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text("Инструкция пользователя", color = uiNavy, fontSize = 21.sp, fontWeight = FontWeight.Bold)
                            Text("Коротко о том, как настроить People Sync и пользоваться основными функциями.", color = uiMuted, fontSize = 13.sp)
                            HorizontalDivider(color = uiDivider)
                            Text("Что такое People Sync", color = uiNavy, fontSize = 17.sp, fontWeight = FontWeight.Bold)
                            Text("People Sync — приложение для синхронизации дней рождения из Telegram с телефонной книгой Android и календарём устройства. Оно помогает находить даты рождения контактов, сохранять выбранные даты в телефонной книге, видеть ближайшие праздники и заранее получать ежегодные напоминания.", color = uiMuted, fontSize = 13.sp)
                            Text("Телефонная книга остаётся основным источником дат для списка ближайших дней рождения. Данные Telegram используются для поиска недостающих дат; существующая дата в контакте не заменяется без вашего подтверждения.", color = uiMuted, fontSize = 13.sp)
                            HorizontalDivider(color = uiDivider)
                            Text("Первый запуск", color = uiNavy, fontSize = 17.sp, fontWeight = FontWeight.Bold)
                            Text("1. Подключите Telegram", color = uiNavy, fontWeight = FontWeight.SemiBold)
                            Text("Откройте «Синхронизация», введите номер телефона с кодом страны и нажмите «Подключить Telegram». Введите код подтверждения. Если Telegram запросит облачный пароль или дополнительное подтверждение, следуйте подсказкам на экране.", color = uiMuted, fontSize = 13.sp)
                            Text("2. Разрешите доступ", color = uiNavy, fontWeight = FontWeight.SemiBold)
                            Text("Разрешите доступ к контактам, чтобы приложение могло прочитать даты рождения и сохранить выбранные вами найденные даты. Для работы с напоминаниями дополнительно разрешите доступ к календарю.", color = uiMuted, fontSize = 13.sp)
                            Text("3. Запустите сканирование", color = uiNavy, fontWeight = FontWeight.SemiBold)
                            Text("Нажмите кнопку сканирования в разделе «Синхронизация». People Sync сопоставит контакты по номерам телефонов и проверит доступные сведения Telegram. Во время проверки можно поставить процесс на паузу, продолжить его или остановить. При паузе или остановке можно перенести уже найденные даты.", color = uiMuted, fontSize = 13.sp)
                            Text("4. Перенесите найденные даты", color = uiNavy, fontWeight = FontWeight.SemiBold)
                            Text("Откройте блок переноса найденных дат, проверьте результат и подтвердите перенос. Даты добавляются в подходящие контакты телефонной книги. Уже сохранённая в телефоне дата не заменяется автоматически.", color = uiMuted, fontSize = 13.sp)
                            Text("5. Проверьте список дней рождения", color = uiNavy, fontWeight = FontWeight.SemiBold)
                            Text("Откройте «Ближайшие дни рождения». Список строится по датам из телефонной книги и автоматически упорядочивается по ближайшей дате. Найти человека можно по имени, номеру телефона или дате.", color = uiMuted, fontSize = 13.sp)
                            Text("6. Настройте напоминания", color = uiNavy, fontWeight = FontWeight.SemiBold)
                            Text("В карточке контакта проверьте статус напоминания. Если его нет, добавьте событие в календарь; если оно уже установлено, приложение покажет соответствующий статус. Для этой функции нужен доступ к календарю.", color = uiMuted, fontSize = 13.sp)
                            Text("7. Поздравьте человека", color = uiNavy, fontWeight = FontWeight.SemiBold)
                            Text("В день рождения нажмите «Поздравить» и выберите удобный способ связи. People Sync не отправляет сообщения и не совершает звонки самостоятельно.", color = uiMuted, fontSize = 13.sp)
                            HorizontalDivider(color = uiDivider)
                            Text("Важно знать", color = uiNavy, fontSize = 17.sp, fontWeight = FontWeight.Bold)
                            Text("• Телефонная книга — основной источник дат для списка дней рождения. Telegram используется для поиска недостающих сведений.\n• Если дата в контакте отличается от найденной в Telegram, не меняйте её без проверки и подтверждения.\n• Telegram может скрывать даты рождения и номера настройками приватности — такие данные недоступны приложению.\n• Если сканирование временно приостановлено из-за ограничений Telegram, дождитесь автоматического продолжения или используйте доступные кнопки управления.\n• Изменения темы и положения кнопки меню доступны в разделе «Настройки».", color = uiMuted, fontSize = 13.sp)
                        }
                    }
                } else if (activePage == "birthdays") {
                    val query = birthdaySearch.trim().lowercase(Locale.ROOT)
                    val queryDigits = query.filter { it.isDigit() }
                    val filteredBirthdays = phoneBirthdays
                        .filter { person ->
                            if (query.isBlank()) true else {
                                val date = person.date
                                val dateVariants = listOf(
                                    date.format(DateTimeFormatter.ofPattern("d.M.yyyy", Locale("ru"))),
                                    date.format(DateTimeFormatter.ofPattern("dd.MM", Locale("ru"))),
                                    date.format(DateTimeFormatter.ofPattern("d MMMM", Locale("ru"))),
                                    date.format(DateTimeFormatter.ofPattern("d MMM", Locale("ru")))
                                )
                                normalize(person.name).contains(normalize(query)) ||
                                    person.phone.lowercase(Locale.ROOT).contains(query) ||
                                    (queryDigits.isNotBlank() && person.phone.filter { it.isDigit() }.contains(queryDigits)) ||
                                    dateVariants.any { it.lowercase(Locale.ROOT).contains(query) || (queryDigits.isNotBlank() && it.filter { ch -> ch.isDigit() }.contains(queryDigits)) }
                            }
                        }
                        .sortedBy { nextBirthdayDate(it.date) }

                    val birthdayListState = rememberLazyListState()
                    val refreshScope = rememberCoroutineScope()
                    val searchCollapsed by remember {
                        derivedStateOf {
                            birthdayListState.firstVisibleItemIndex > 2 ||
                                (birthdayListState.firstVisibleItemIndex == 2 && birthdayListState.firstVisibleItemScrollOffset > 72)
                        }
                    }
                    val searchFieldFraction by animateFloatAsState(
                        targetValue = if (searchCollapsed) 0.82f else 1f,
                        animationSpec = tween(durationMillis = 320, easing = FastOutSlowInEasing),
                        label = "birthdaySearchWidth"
                    )
                    var scrollbarDragging by remember { mutableStateOf(false) }
                    var scrollbarTouchY by remember { mutableFloatStateOf(0f) }
                    val scrollbarHaloAlpha by animateFloatAsState(
                        targetValue = if (scrollbarDragging) 1f else 0f,
                        animationSpec = tween(durationMillis = if (scrollbarDragging) 90 else 0),
                        label = "scrollbarHaloAlpha"
                    )
                    val scrollbarVisibility by animateFloatAsState(
                        targetValue = if (searchCollapsed) 1f else 0f,
                        animationSpec = tween(durationMillis = 220, easing = FastOutSlowInEasing),
                        label = "scrollbarVisibility"
                    )
                    val pullDistance = remember { androidx.compose.runtime.mutableFloatStateOf(0f) }
                    val pullIndicatorHeight by animateDpAsState(
                        targetValue = if (birthdayRefreshing) 54.dp else
                            (pullDistance.floatValue / context.resources.displayMetrics.density).coerceIn(0f, 54f).dp,
                        animationSpec = tween(durationMillis = 110, easing = FastOutSlowInEasing),
                        label = "birthdayPullIndicatorHeight"
                    )
                    val currentBirthdayPage by rememberUpdatedState(activePage)
                    val currentBirthdayRefreshing by rememberUpdatedState(birthdayRefreshing)
                    val birthdayPullConnection = remember {
                        object : NestedScrollConnection {
                            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                                // When a pull is already in progress, let an upward finger movement
                                // retract the indicator instead of scrolling the list underneath it.
                                if (currentBirthdayPage == "birthdays" && !currentBirthdayRefreshing &&
                                    source == NestedScrollSource.UserInput &&
                                    available.y < 0f && pullDistance.floatValue > 0f) {
                                    val consumed = minOf(-available.y, pullDistance.floatValue)
                                    pullDistance.floatValue -= consumed
                                    return Offset(0f, -consumed)
                                }
                                return Offset.Zero
                            }

                            override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
                                // Accumulate only the downward distance the list could not consume
                                // at its top edge. This is the standard nested-scroll pull pattern.
                                if (currentBirthdayPage == "birthdays" && !currentBirthdayRefreshing &&
                                    source == NestedScrollSource.UserInput &&
                                    available.y > 0f &&
                                    birthdayListState.firstVisibleItemIndex == 0 &&
                                    birthdayListState.firstVisibleItemScrollOffset == 0) {
                                    // Only stretch the screen when the list is truly at its
                                    // absolute top. Dampen the gesture for a controlled pull.
                                    val delta = (available.y * 0.62f)
                                        .coerceAtMost(180f - pullDistance.floatValue)
                                        .coerceAtLeast(0f)
                                    pullDistance.floatValue += delta
                                    return Offset(0f, delta / 0.62f)
                                }
                                return Offset.Zero
                            }

                            override suspend fun onPreFling(available: Velocity): Velocity {
                                if (pullDistance.floatValue >= 90f && !currentBirthdayRefreshing) {
                                    birthdayRefreshing = true
                                    birthdayRefreshProgress = 0.02f
                                    birthdayRefreshStage = 0
                                    birthdayRefreshNotice = "Обновляем телефонную книгу и календарь…"
                                    refreshBirthdaysAndDetectChanges { contactsUpdated ->
                                        refreshScope.launch {
                                            try {
                                                if (!contactsUpdated) throw IllegalStateException("Contacts refresh failed")
                                                birthdayRefreshProgress = maxOf(birthdayRefreshProgress, 0.72f)
                                                birthdayRefreshStage = 1
                                                hasReadCalendarPermission =
                                                    ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED
                                                if (hasReadCalendarPermission) {
                                                    birthdayRefreshProgress = maxOf(birthdayRefreshProgress, 0.74f)
                                                    val result = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                                        loadCalendarReminderStatuses(phoneBirthdays)
                                                    }
                                                    calendarReminderStatuses = result
                                                } else {
                                                    calendarReminderStatuses = emptyMap()
                                                }
                                                birthdayRefreshProgress = 1f
                                                birthdayRefreshNotice = "Данные обновлены"
                                                // Inline refresh notice replaces the Android Toast.
                                            } catch (_: Exception) {
                                                birthdayRefreshNotice = "Не удалось обновить данные"
                                                // Inline error notice replaces the Android Toast.
                                            } finally {
                                                // Keep the list gently displaced while the result
                                                // message is visible, then return it smoothly.
                                                birthdayRefreshing = false
                                                pullDistance.floatValue = 0f
                                                kotlinx.coroutines.delay(2200L)
                                                birthdayRefreshNotice = null
                                                pullDistance.floatValue = 0f
                                            }
                                        }
                                    }
                                }
                                // Сбрасываем жест сразу после отпускания пальца.
                                // Это гарантирует, что индикатор не останется висеть,
                                // даже если порог обновления не был достигнут.
                                pullDistance.floatValue = 0f
                                return Velocity.Zero
                            }

                            override suspend fun onPostFling(consumed: Velocity, available: Velocity): Velocity {
                                // Дополнительный сброс после завершения инерционного скролла.
                                pullDistance.floatValue = 0f
                                return Velocity.Zero
                            }
                        }
                    }
                    Box(Modifier.fillMaxSize().nestedScroll(birthdayPullConnection)) {
                        androidx.compose.foundation.lazy.LazyColumn(
                            state = birthdayListState,
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(end = 12.dp)
                                .graphicsLayer { translationY = pullDistance.floatValue },
                            contentPadding = PaddingValues(bottom = 16.dp)
                        ) {
                        item(key = "birthday_intro") {
                            Card(
                                modifier = Modifier.fillMaxWidth(),
                                colors = CardDefaults.cardColors(containerColor = uiCard)
                            ) {
                                Column(Modifier.fillMaxWidth().padding(16.dp)) {
                                    Text("Ближайшие дни рождения", color = uiNavy, fontSize = 19.sp, fontWeight = FontWeight.Bold)
                                    Text("Всего именинников: ${phoneBirthdays.size}", color = uiBlue, fontWeight = FontWeight.SemiBold, fontSize = 14.sp, modifier = Modifier.padding(top = 4.dp))
                                    Spacer(Modifier.height(8.dp))
                                    Text("Список автоматически загружается из телефонной книги и обновляется при изменении контактов.", color = uiMuted, fontSize = 12.sp)
                                    if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
                                        Text("Чтобы загрузить дни рождения, разрешите People Sync доступ к телефонной книге.", color = uiMuted)
                                        Spacer(Modifier.height(10.dp))
                                        Button(
                                            onClick = { readContactsPermissionLauncher.launch(Manifest.permission.READ_CONTACTS) },
                                            modifier = Modifier.fillMaxWidth()
                                        ) { Text("Разрешить доступ к контактам") }
                                    } else if (phoneBirthdays.isEmpty()) {
                                        Text("В телефонной книге пока нет сохранённых дат рождения.", color = uiMuted)
                                    }
                                }
                            }
                        }
                        stickyHeader(key = "birthday_search") {
                            Surface(
                                modifier = Modifier.fillMaxWidth(),
                                color = uiBackground
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 8.dp),
                                    verticalAlignment = androidx.compose.ui.Alignment.CenterVertically
                                ) {
                                    OutlinedTextField(
                                        value = birthdaySearch,
                                        onValueChange = { birthdaySearch = it },
                                        modifier = Modifier.fillMaxWidth(searchFieldFraction),
                                        singleLine = true,
                                        shape = RoundedCornerShape(28.dp),
                                        placeholder = { Text("Поиск по имени, номеру или дате", maxLines = 1, fontSize = 13.sp) },
                                        leadingIcon = { Text("⌕", color = uiBlue, fontSize = 24.sp) },
                                        trailingIcon = {
                                            if (birthdaySearch.isNotBlank()) {
                                                TextButton(onClick = { birthdaySearch = "" }) { Text("Очистить") }
                                            }
                                        },
                                        colors = OutlinedTextFieldDefaults.colors(
                                            focusedBorderColor = uiBlue,
                                            unfocusedBorderColor = uiBlue.copy(alpha = 0.78f),
                                            focusedLeadingIconColor = uiBlue,
                                            unfocusedLeadingIconColor = uiBlue
                                        )
                                    )
                                    if (searchCollapsed) {
                                        Spacer(Modifier.width(6.dp))
                                        Surface(
                                            modifier = Modifier.size(44.dp).clickable {
                                                refreshScope.launch { birthdayListState.animateScrollToItem(0) }
                                            },
                                            shape = RoundedCornerShape(14.dp),
                                            color = uiBlue.copy(alpha = 0.07f),
                                            border = BorderStroke(1.2.dp, uiBlue.copy(alpha = 0.72f))
                                        ) {
                                            Box(contentAlignment = androidx.compose.ui.Alignment.Center) {
                                                Text("↑", color = uiBlue, fontSize = 23.sp, fontWeight = FontWeight.SemiBold)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        if (query.isNotBlank()) {
                            item(key = "birthday_search_count") {
                                Text("Найдено: ${filteredBirthdays.size}", color = uiBlue, fontSize = 12.sp, modifier = Modifier.padding(top = 6.dp))
                            }
                        }
                        if (filteredBirthdays.isEmpty() && phoneBirthdays.isNotEmpty()) {
                            item(key = "birthday_no_results") {
                                Text("По вашему запросу ничего не найдено.", color = uiMuted, fontSize = 13.sp, modifier = Modifier.fillMaxWidth().padding(top = 12.dp))
                            }
                        }
                        items(filteredBirthdays.size, key = { index -> filteredBirthdays[index].phone + "_" + filteredBirthdays[index].date.toString() }) { index ->
                            val person = filteredBirthdays[index]
                            val next = nextBirthdayDate(person.date)
                            val isToday = next == LocalDate.now()
                            val cardColor = if (isToday) { if (darkTheme) Color(0xFF203D36) else Color(0xFFE7F5E9) } else { if (darkTheme) Color(0xFF1B2A40) else Color(0xFFF7F9FC) }
                            val textColor = if (isToday && !darkTheme) Color(0xFF23643A) else uiNavy
                            Card(
                                modifier = Modifier.fillMaxWidth().padding(vertical = 5.dp),
                                colors = CardDefaults.cardColors(
                                    containerColor = if (!darkTheme && !isToday) Color(0xFFF9FBFF) else cardColor
                                ),
                                border = androidx.compose.foundation.BorderStroke(
                                    if (isToday) 1.6.dp else 1.dp,
                                    if (isToday) Color(0xFF2E9D50) else if (!darkTheme) Color(0xFFD8E5F8) else Color(0xFF34445D)
                                )
                            ) {
                                Column(Modifier.fillMaxWidth().padding(12.dp)) {
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                                        Text(person.name, color = textColor, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                                        if (isToday) Surface(color = Color(0xFF2E7D32), shape = MaterialTheme.shapes.small) {
                                            Text("Сегодня", color = Color.White, fontSize = 10.sp, modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp))
                                        }
                                    }
                                    if (person.phone.isNotBlank()) Text(person.phone, color = textColor, fontSize = 12.sp)
                                    if (person.dateChosen) {
                                        Text(if (person.yearKnown) person.date.format(DateTimeFormatter.ofPattern("d MMMM yyyy", Locale("ru"))) else person.date.format(DateTimeFormatter.ofPattern("d MMMM", Locale("ru"))), color = textColor, fontSize = 13.sp)
                                    } else {
                                        Text("Нужно выбрать дату рождения", color = if (darkTheme) Color(0xFFFFD18A) else Color(0xFF9A5A00), fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                                    }
                                    val personKey = birthdayIdentity(person)
                                    if (person.alternativeDates.size > 1 && !person.dateChosen) {
                                        Spacer(Modifier.height(10.dp))
                                        Card(
                                            modifier = Modifier.fillMaxWidth(),
                                            colors = CardDefaults.cardColors(containerColor = if (darkTheme) Color(0xFF3A3020) else Color(0xFFFFF7E8)),
                                            shape = RoundedCornerShape(14.dp)
                                        ) {
                                            Column(Modifier.fillMaxWidth().padding(12.dp)) {
                                                Text("Найдены разные даты в дубликатах контакта", color = if (darkTheme) Color(0xFFFFD18A) else Color(0xFF8A5700), fontWeight = FontWeight.SemiBold, fontSize = 12.sp)
                                                Text("Номер телефона совпадает. Выберите правильную дату — решение сохранится для этого номера.", color = textColor, fontSize = 12.sp, modifier = Modifier.padding(top = 5.dp))
                                                person.alternativeDates.forEach { optionDate ->
                                                    OutlinedButton(
                                                        onClick = {
                                                            val digits = person.phone.filter { it.isDigit() }
                                                            if (digits.isNotBlank()) {
                                                                context.getSharedPreferences("people_sync_duplicate_birthday_choices", android.content.Context.MODE_PRIVATE)
                                                                    .edit().putString(digits, optionDate.toString()).apply()
                                                            }
                                                            phoneBirthdays = phoneBirthdays.map { current ->
                                                                if (birthdayIdentity(current) == personKey) current.copy(date = optionDate, dateChosen = true) else current
                                                            }.sortedBy { nextBirthdayDate(it.date) }
                                                            Toast.makeText(context, "Дата рождения сохранена.", Toast.LENGTH_SHORT).show()
                                                        },
                                                        modifier = Modifier.fillMaxWidth(),
                                                        shape = RoundedCornerShape(12.dp)
                                                    ) {
                                                        Text("Выбрать " + optionDate.format(DateTimeFormatter.ofPattern("d MMMM", Locale("ru"))))
                                                    }
                                                }
                                            }
                                        }
                                    }
                                    val pendingCalendar = pendingCalendarChanges.firstOrNull { birthdayIdentity(it) == personKey }
                                    val reminderInstalled = calendarReminderStatuses[personKey] == true
                                    val telegramBirthday = telegramBirthdayDates[personKey]
                                    val telegramDate = telegramBirthday?.date
                                    if (telegramBirthday != null && telegramDate != null && acceptedTelegramDates[personKey] != telegramDate) {
                                        Spacer(Modifier.height(10.dp))
                                        Card(
                                            modifier = Modifier.fillMaxWidth(),
                                            colors = CardDefaults.cardColors(containerColor = if (darkTheme) Color(0xFF3A3020) else Color(0xFFFFF7E8)),
                                            shape = RoundedCornerShape(14.dp)
                                        ) {
                                            Column(Modifier.fillMaxWidth().padding(12.dp)) {
                                                Text("Дата рождения в Telegram отличается", color = if (darkTheme) Color(0xFFFFD18A) else Color(0xFF8A5700), fontWeight = FontWeight.SemiBold, fontSize = 12.sp)
                                                val phoneDatePattern = if (person.yearKnown) "d MMMM yyyy" else "d MMMM"
                                                val telegramDatePattern = if (telegramBirthday.yearKnown) "d MMMM yyyy" else "d MMMM"
                                                Text("В телефонной книге: " + person.date.format(DateTimeFormatter.ofPattern(phoneDatePattern, Locale("ru"))), color = textColor, fontSize = 13.sp, modifier = Modifier.padding(top = 5.dp))
                                                Text("В Telegram: " + telegramDate.format(DateTimeFormatter.ofPattern(telegramDatePattern, Locale("ru"))), color = textColor, fontSize = 13.sp)
                                                Spacer(Modifier.height(10.dp))
                                                Button(
                                                    enabled = !correctingBirthday,
                                                    onClick = {
                                                        correctingBirthday = true
                                                        Thread {
                                                            val success = updateContactBirthday(telegramBirthday)
                                                            mainHandler.post {
                                                                correctingBirthday = false
                                                                if (success) {
                                                                    telegramBirthdayDates = telegramBirthdayDates - personKey
                                                                    acceptedTelegramDates = acceptedTelegramDates - personKey
                                                                    telegramDecisionPrefs.edit().remove(personKey).apply()
                                                                    refreshBirthdaysAndDetectChanges()
                                                                    Toast.makeText(context, "Дата рождения сохранена и проверена в контакте.", Toast.LENGTH_LONG).show()
                                                                } else {
                                                                    Toast.makeText(context, "Не удалось подтвердить сохранение даты. Контакт не изменён.", Toast.LENGTH_LONG).show()
                                                                }
                                                            }
                                                        }.start()
                                                    },
                                                    modifier = Modifier.fillMaxWidth(),
                                                    shape = RoundedCornerShape(14.dp)
                                                ) { Text(if (correctingBirthday) "Обновляем…" else "Обновить по данным Telegram") }
                                                OutlinedButton(
                                                    onClick = {
                                                        acceptedTelegramDates = acceptedTelegramDates + (personKey to telegramDate)
                                                        telegramDecisionPrefs.edit().putString(personKey, telegramDate.toString()).apply()
                                                        refreshBirthdaysAndDetectChanges()
                                                        telegramBirthdayDates = telegramBirthdayDates - personKey
                                                    },
                                                    modifier = Modifier.fillMaxWidth(),
                                                    shape = RoundedCornerShape(14.dp)
                                                ) { Text("Оставить без изменений") }
                                            }
                                        }
                                    }
                                    Spacer(Modifier.height(8.dp))
                                    if (reminderInstalled && pendingCalendar == null) {
                                        Row(Modifier.fillMaxWidth(), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                                            Text("✓", color = Color(0xFF2E9D50), fontWeight = FontWeight.Bold, fontSize = 17.sp)
                                            Spacer(Modifier.width(6.dp))
                                            Text("Напоминание установлено", color = if (darkTheme) Color(0xFF8FE0A7) else Color(0xFF267A3B), fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                                        }
                                        Spacer(Modifier.height(6.dp))
                                        OutlinedButton(
                                            onClick = { selectedReminderCancellation = person },
                                            modifier = Modifier.fillMaxWidth(),
                                            shape = RoundedCornerShape(18.dp),
                                            colors = ButtonDefaults.outlinedButtonColors(contentColor = if (darkTheme) Color(0xFFFF9A9A) else Color(0xFFB3261E))
                                        ) { Text("Отменить напоминание") }
                                    } else {
                                        OutlinedButton(
                                            onClick = {
                                                if (!calendarActionInProgress) {
                                                    val target = pendingCalendar ?: person
                                                    selectedCalendarUpdate = target
                                                    val permissions = arrayOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR)
                                                    if (permissions.all { ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED }) {
                                                        calendarActionInProgress = true
                                                        calendarActionScope.launch {
                                                            val success = withContext(Dispatchers.IO) { updateCalendarBirthday(target) }
                                                            if (success) {
                                                                calendarReminderStatuses = calendarReminderStatuses + (personKey to true)
                                                                pendingCalendarChanges = pendingCalendarChanges.filterNot { birthdayIdentity(it) == personKey }
                                                                val array = JSONArray()
                                                                pendingCalendarChanges.forEach { item -> array.put(JSONObject().put("name", item.name).put("date", item.date.toString()).put("phone", item.phone)) }
                                                                calendarPendingPrefs.edit().putString("items", array.toString()).apply()
                                                                refreshCalendarReminderStatuses()
                                                            }
                                                            Toast.makeText(context, if (success) "Напоминание добавлено или обновлено." else "Не удалось добавить напоминание.", Toast.LENGTH_LONG).show()
                                                            selectedCalendarUpdate = null
                                                            calendarActionInProgress = false
                                                        }
                                                    } else {
                                                        calendarUpdatePermissionPending = true
                                                        calendarPermissionLauncher.launch(permissions)
                                                    }
                                                }
                                            },
                                            enabled = !calendarActionInProgress,
                                            modifier = Modifier.fillMaxWidth(),
                                            shape = RoundedCornerShape(18.dp)
                                        ) { Text(if (calendarActionInProgress) "Устанавливаем…" else if (pendingCalendar != null) "Обновить напоминание" else "Добавить напоминание") }
                                    }
                                    if (isToday) {
                                        Spacer(Modifier.height(8.dp))
                                        Button(onClick = { greetingPerson = person }, modifier = Modifier.fillMaxWidth(), colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF2E7D32))) { Text("Поздравить") }
                                    }
                                }
                            }
                        }
                        }
                        // Keep the spinner/result notice attached to the top edge of
                        // the list: hide it while the user scrolls down and reveal it
                        // again when they return to the top, even if refresh is ongoing.
                        val birthdayListAtTop =
                            birthdayListState.firstVisibleItemIndex == 0 &&
                            birthdayListState.firstVisibleItemScrollOffset == 0
                        val showRefreshHeader =
                            birthdayListAtTop &&
                            (pullDistance.floatValue > 0f || birthdayRefreshing || birthdayRefreshNotice != null)
                        if (showRefreshHeader) {
                            Box(
                                modifier = Modifier
                                    .align(androidx.compose.ui.Alignment.TopCenter)
                                    // The birthday content starts directly at the intro card.
                                    // Lift the refresh indicator into the clear gap below the app title.
                                    .offset(y = (-30).dp)
                                    .fillMaxWidth()
                                    .height(if (birthdayRefreshing || birthdayRefreshNotice != null) 34.dp else pullIndicatorHeight),
                                contentAlignment = androidx.compose.ui.Alignment.Center
                            ) {
                                if (birthdayRefreshing || birthdayRefreshNotice == null) {
                                    val shimmerTransition = rememberInfiniteTransition(label = "refreshShimmer")
                                    val shimmerProgress by shimmerTransition.animateFloat(
                                        initialValue = 0f,
                                        targetValue = 1f,
                                        animationSpec = infiniteRepeatable(
                                            animation = tween(durationMillis = 1050, easing = LinearEasing),
                                            repeatMode = RepeatMode.Reverse
                                        ),
                                        label = "refreshShimmerProgress"
                                    )
                                    val animatedFill by animateFloatAsState(
                                        targetValue = birthdayRefreshProgress.coerceIn(0f, 1f),
                                        animationSpec = tween(durationMillis = 420, easing = FastOutSlowInEasing),
                                        label = "birthdayRefreshFill"
                                    )
                                    val activeColor = if (darkTheme) Color(0xFFEAF4FF) else uiBlue
                                    Canvas(modifier = Modifier.width(184.dp).height(5.dp)) {
                                        val borderWidth = 0.7.dp.toPx()
                                        val outerRadius = androidx.compose.ui.geometry.CornerRadius(size.height / 2f)
                                        drawRoundRect(
                                            color = if (darkTheme) Color(0xFF91BCEB) else Color(0xFF527DBB),
                                            cornerRadius = outerRadius,
                                            style = androidx.compose.ui.graphics.drawscope.Stroke(width = borderWidth)
                                        )
                                        val inset = borderWidth + 1.dp.toPx()
                                        val innerWidth = (size.width - inset * 2f).coerceAtLeast(0f)
                                        val innerHeight = (size.height - inset * 2f).coerceAtLeast(0f)
                                        drawRoundRect(
                                            color = if (darkTheme) Color(0xFF26374D) else Color(0xFFDCE8F8),
                                            topLeft = Offset(inset, inset),
                                            size = androidx.compose.ui.geometry.Size(innerWidth, innerHeight),
                                            cornerRadius = androidx.compose.ui.geometry.CornerRadius(innerHeight / 2f)
                                        )
                                        val fillWidth = innerWidth * animatedFill
                                        if (fillWidth > 0f) {
                                            drawRoundRect(
                                                color = activeColor,
                                                topLeft = Offset(inset, inset),
                                                size = androidx.compose.ui.geometry.Size(fillWidth, innerHeight),
                                                cornerRadius = androidx.compose.ui.geometry.CornerRadius(innerHeight / 2f)
                                            )
                                            val glowX = inset + fillWidth
                                            val glowRadius = innerHeight * 1.8f
                                            drawCircle(
                                                brush = Brush.radialGradient(
                                                    colors = listOf(activeColor.copy(alpha = 0.9f), activeColor.copy(alpha = 0f)),
                                                    center = Offset(glowX, size.height / 2f),
                                                    radius = glowRadius
                                                ),
                                                radius = glowRadius,
                                                center = Offset(glowX, size.height / 2f)
                                            )
                                            val pulseWidth = innerWidth * 0.12f
                                            val pulseLeft = (glowX - pulseWidth / 2f).coerceIn(inset, (inset + fillWidth - pulseWidth).coerceAtLeast(inset))
                                            drawRoundRect(
                                                brush = Brush.horizontalGradient(
                                                    colors = listOf(activeColor.copy(alpha = 0f), Color.White.copy(alpha = 0.85f), activeColor.copy(alpha = 0f)),
                                                    startX = pulseLeft,
                                                    endX = pulseLeft + pulseWidth
                                                ),
                                                topLeft = Offset(pulseLeft, inset),
                                                size = androidx.compose.ui.geometry.Size(pulseWidth.coerceAtMost(fillWidth), innerHeight),
                                                cornerRadius = androidx.compose.ui.geometry.CornerRadius(innerHeight / 2f)
                                            )
                                        }
                                    }
                                } else {
                                    Surface(
                                        color = if (birthdayRefreshNotice == "Данные обновлены") {
                                            if (darkTheme) Color(0xFF203D36) else Color(0xFFE7F5E9)
                                        } else {
                                            if (darkTheme) Color(0xFF3A3020) else Color(0xFFFFF3E0)
                                        },
                                        shape = RoundedCornerShape(14.dp),
                                        tonalElevation = 0.dp
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 3.dp),
                                            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically
                                        ) {
                                            Text(
                                                if (birthdayRefreshNotice == "Данные обновлены") "✓" else "!",
                                                color = if (birthdayRefreshNotice == "Данные обновлены") Color(0xFF2E9D50) else uiBlue,
                                                fontWeight = FontWeight.Bold,
                                                fontSize = 11.sp,
                                                lineHeight = 12.sp
                                            )
                                            Spacer(Modifier.width(5.dp))
                                            Text(
                                                birthdayRefreshNotice.orEmpty(),
                                                color = uiNavy,
                                                fontSize = 10.sp,
                                                lineHeight = 12.sp,
                                                maxLines = 1
                                            )
                                        }
                                    }
                                }
                            }
                        }
                        val totalScrollItems = birthdayListState.layoutInfo.totalItemsCount
                        if (totalScrollItems > 1) {
                            Canvas(
                                modifier = Modifier
                                    .align(androidx.compose.ui.Alignment.CenterEnd)
                                    .offset(x = 3.dp)
                                    .width(16.dp)
                                    .fillMaxHeight()
                                    .padding(top = 76.dp, bottom = 8.dp)
                                    .alpha(scrollbarVisibility)
                                    .then(if (searchCollapsed) Modifier.pointerInput(Unit) {
                                        val trackHeight = size.height.toFloat().coerceAtLeast(1f)
                                        var dragGrabOffset = 0f
                                        var dragThumbActive = false
                                        try {
                                        detectDragGestures(
                                            onDragStart = { position ->
                                                val info = birthdayListState.layoutInfo
                                                val currentTotal = info.totalItemsCount.coerceAtLeast(1)
                                                val currentVisible = info.visibleItemsInfo.size.coerceAtLeast(1)
                                                val averageItemSize = info.visibleItemsInfo
                                                    .map { it.size.toFloat() }
                                                    .average()
                                                    .toFloat()
                                                    .coerceAtLeast(1f)
                                                val currentThumb = (trackHeight * currentVisible / currentTotal).coerceIn(44.dp.toPx(), trackHeight)
                                                val currentTravel = (trackHeight - currentThumb).coerceAtLeast(1f)
                                                val maxItemPosition = (currentTotal - currentVisible).coerceAtLeast(1)
                                                val currentPosition = birthdayListState.firstVisibleItemIndex +
                                                    birthdayListState.firstVisibleItemScrollOffset / averageItemSize
                                                val currentFraction = (currentPosition / maxItemPosition).coerceIn(0f, 1f)
                                                val currentTop = currentTravel * currentFraction
                                                val thumbHitSlop = 4.dp.toPx()
                                                val thumbCenterX = size.width / 2f
                                                dragThumbActive =
                                                    position.y in currentTop..(currentTop + currentThumb) &&
                                                    kotlin.math.abs(position.x - thumbCenterX) <= 3.dp.toPx() + thumbHitSlop
                                                scrollbarDragging = dragThumbActive
                                                if (dragThumbActive) dragGrabOffset = position.y - currentTop
                                                scrollbarTouchY = position.y
                                            },
                                            onDragEnd = {
                                                dragThumbActive = false
                                                scrollbarDragging = false
                                            },
                                            onDragCancel = {
                                                dragThumbActive = false
                                                scrollbarDragging = false
                                            },
                                            onDrag = { change, _ ->
                                                if (dragThumbActive) {
                                                    change.consume()
                                                    scrollbarTouchY = change.position.y
                                                    val info = birthdayListState.layoutInfo
                                                    val currentTotal = info.totalItemsCount.coerceAtLeast(1)
                                                    val currentVisible = info.visibleItemsInfo.size.coerceAtLeast(1)
                                                    val averageItemSize = info.visibleItemsInfo
                                                        .map { it.size.toFloat() }
                                                        .average()
                                                        .toFloat()
                                                        .coerceAtLeast(1f)
                                                    val thumb = (trackHeight * currentVisible / currentTotal).coerceIn(44.dp.toPx(), trackHeight)
                                                    val travel = (trackHeight - thumb).coerceAtLeast(1f)
                                                    val maxItemPosition = (currentTotal - currentVisible).coerceAtLeast(1)
                                                    val currentPosition = birthdayListState.firstVisibleItemIndex +
                                                        birthdayListState.firstVisibleItemScrollOffset / averageItemSize
                                                    val currentTop = travel * (currentPosition / maxItemPosition).coerceIn(0f, 1f)
                                                    val targetTop = (change.position.y - dragGrabOffset).coerceIn(0f, travel)
                                                    val targetDelta = targetTop - currentTop
                                                    val maxScrollPx = (averageItemSize * currentTotal - info.viewportSize.height)
                                                        .coerceAtLeast(0f)
                                                    if (maxScrollPx > 0f) {
                                                        // Slightly damp the mapping so a deliberate drag remains easy to follow.
                                                        val scrollDelta = targetDelta * maxScrollPx / travel
                                                        refreshScope.launch {
                                                            birthdayListState.scrollBy(scrollDelta)
                                                        }
                                                    }
                                                }
                                            }
                                        )
                                        } finally {
                                            // Clear the halo even if pointer input is cancelled or restarted.
                                            dragThumbActive = false
                                            scrollbarDragging = false
                                        }
                                    } else Modifier)
                            ) {
                                val total = birthdayListState.layoutInfo.totalItemsCount.coerceAtLeast(1)
                                val visible = birthdayListState.layoutInfo.visibleItemsInfo.size.coerceAtLeast(1)
                                val thumbHeight = (size.height * visible / total).coerceIn(44.dp.toPx(), size.height)
                                val maxIndex = (total - visible).coerceAtLeast(1)
                                val averageItemSize = birthdayListState.layoutInfo.visibleItemsInfo
                                    .map { it.size.toFloat() }
                                    .average()
                                    .toFloat()
                                    .coerceAtLeast(1f)
                                val currentPosition = birthdayListState.firstVisibleItemIndex +
                                    birthdayListState.firstVisibleItemScrollOffset / averageItemSize
                                val fraction = (currentPosition / maxIndex).coerceIn(0f, 1f)
                                val top = (size.height - thumbHeight) * fraction
                                drawRoundRect(
                                    color = uiMuted.copy(alpha = 0.16f),
                                    topLeft = Offset(size.width / 2f - 1.5.dp.toPx(), 0f),
                                    size = Size(3.dp.toPx(), size.height),
                                    cornerRadius = CornerRadius(2.dp.toPx())
                                )
                                if (scrollbarHaloAlpha > 0f) {
                                    val thumbCenter = Offset(size.width / 2f, top + thumbHeight / 2f)
                                    drawCircle(
                                        color = uiBlue.copy(alpha = 0.26f * scrollbarHaloAlpha),
                                        radius = 27.dp.toPx(),
                                        center = thumbCenter
                                    )
                                    drawCircle(
                                        color = Color.White.copy(alpha = 0.28f * scrollbarHaloAlpha),
                                        radius = 17.dp.toPx(),
                                        center = thumbCenter
                                    )
                                }
                                drawRoundRect(
                                    color = uiBlue.copy(alpha = 0.82f),
                                    topLeft = Offset(size.width / 2f - 3.dp.toPx(), top),
                                    size = Size(6.dp.toPx(), thumbHeight.coerceAtLeast(44.dp.toPx())),
                                    cornerRadius = CornerRadius(6.dp.toPx())
                                )
                            }
                        }
                    }
                }
                selectedReminderCancellation?.let { birthdayToCancel ->
                    AlertDialog(
                        onDismissRequest = { selectedReminderCancellation = null },
                        title = { Text("Отменить напоминание?") },
                        text = { Text("Уведомление о дне рождения для контакта «${birthdayToCancel.name}» будет отключено. Дата рождения в телефонной книге останется без изменений.") },
                        confirmButton = {
                            TextButton(
                                enabled = !calendarActionInProgress,
                                onClick = {
                                    if (!calendarActionInProgress) {
                                        val permissions = arrayOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR)
                                        if (permissions.all { ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED }) {
                                            calendarActionInProgress = true
                                            calendarActionScope.launch {
                                                val success = withContext(Dispatchers.IO) {
                                                    cancelCalendarBirthdayReminder(context.contentResolver, birthdayToCancel)
                                                }
                                                if (success) {
                                                    calendarReminderStatuses = calendarReminderStatuses + (birthdayIdentity(birthdayToCancel) to false)
                                                    refreshCalendarReminderStatuses()
                                                    Toast.makeText(context, "Напоминание отменено.", Toast.LENGTH_LONG).show()
                                                } else {
                                                    Toast.makeText(context, "Не удалось отменить напоминание.", Toast.LENGTH_LONG).show()
                                                }
                                                selectedReminderCancellation = null
                                                calendarActionInProgress = false
                                            }
                                        } else {
                                            Toast.makeText(context, "Разрешите доступ к календарю и повторите действие.", Toast.LENGTH_LONG).show()
                                            calendarUpdatePermissionPending = true
                                            calendarPermissionLauncher.launch(permissions)
                                            selectedReminderCancellation = null
                                        }
                                    }
                                }
                            ) { Text(if (calendarActionInProgress) "Отменяем…" else "Отменить") }
                        },
                        dismissButton = {
                            TextButton(onClick = { selectedReminderCancellation = null }) { Text("Оставить") }
                        },
                        containerColor = uiCard,
                        titleContentColor = uiNavy,
                        textContentColor = uiMuted
                    )
                }
                if (selectedDateCorrection != null) {
                    val (phoneItem, telegramItem) = selectedDateCorrection!!
                    AlertDialog(
                        onDismissRequest = { if (!correctingBirthday) selectedDateCorrection = null },
                        title = { Text("Исправить дату рождения?") },
                        text = { Text("Для контакта «${phoneItem.name}» дата в телефонной книге изменится с ${phoneItem.date.format(DateTimeFormatter.ofPattern("d MMMM", Locale("ru")))} на ${telegramItem.date.format(DateTimeFormatter.ofPattern("d MMMM", Locale("ru")))} по данным Telegram. Изменение произойдёт только после подтверждения.") },
                        confirmButton = {
                            TextButton(enabled = !correctingBirthday, onClick = {
                                correctingBirthday = true
                                Thread {
                                    val success = updateContactBirthday(telegramItem)
                                    mainHandler.post {
                                        correctingBirthday = false
                                        if (success) {
                                            refreshBirthdaysAndDetectChanges()
                                            Toast.makeText(context, "Дата рождения исправлена.", Toast.LENGTH_LONG).show()
                                        } else {
                                            Toast.makeText(context, "Не удалось изменить дату. Проверь разрешение на контакты и совпадение номера.", Toast.LENGTH_LONG).show()
                                        }
                                        selectedDateCorrection = null
                                    }
                                }.start()
                            }) { Text(if (correctingBirthday) "Исправляем…" else "Исправить") }
                        },
                        dismissButton = { TextButton(enabled = !correctingBirthday, onClick = { selectedDateCorrection = null }) { Text("Отмена") } }
                    )
                }
                if (showCalendarChanges) {
                    val dismissCalendarChanges = {
                        calendarChanges.forEach { item ->
                            calendarChangeDismissedPrefs.edit()
                                .putBoolean("${birthdayIdentity(item)}|${item.date}", true)
                                .apply()
                        }
                        showCalendarChanges = false
                    }
                    AlertDialog(
                        onDismissRequest = dismissCalendarChanges,
                        title = { Text("Обновились дни рождения") },
                        text = {
                            Column {
                                Text("В телефонной книге добавлены или изменены даты. Добавить или обновить напоминания People Sync в календаре?")
                                Spacer(Modifier.height(8.dp))
                                calendarChanges.forEach { item -> Text("• " + item.name + " — " + item.date.format(DateTimeFormatter.ofPattern("d MMMM", Locale("ru"))), color = uiNavy, fontSize = 13.sp) }
                            }
                        },
                        confirmButton = {
                            TextButton(onClick = {
                                val permissions = arrayOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR)
                                if (permissions.all { ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED }) {
                                    val count = calendarChanges.count { updateCalendarBirthday(it) }
                                    Toast.makeText(context, "Напоминания добавлены или обновлены: " + count + " из " + calendarChanges.size, Toast.LENGTH_LONG).show()
                                    showCalendarChanges = false
                                } else {
                                    calendarUpdatePermissionPending = true
                                    showCalendarChanges = false
                                    calendarPermissionLauncher.launch(permissions)
                                }
                            }) { Text("Обновить календарь") }
                        },
                        dismissButton = { TextButton(onClick = dismissCalendarChanges) { Text("Позже самостоятельно") } }
                    )
                }
                greetingPerson?.let { person ->
                    val digits = person.phone.filter { it.isDigit() }
                    val internationalNumber = when {
                        digits.isBlank() -> ""
                        person.phone.trim().startsWith("+") -> "+$digits"
                        digits.startsWith("00") -> "+${digits.drop(2)}"
                        Locale.getDefault().country.equals("RU", ignoreCase = true) && digits.length == 11 && digits.startsWith("8") -> "+7${digits.drop(1)}"
                        Locale.getDefault().country.equals("RU", ignoreCase = true) && digits.length == 10 -> "+7$digits"
                        else -> "+$digits"
                    }
                    AlertDialog(
                        onDismissRequest = { greetingPerson = null },
                        title = { Text("Поздравить " + person.name + "?") },
                        text = {
                            Column {
                                Text("Выбери способ связи. Сообщение или звонок будут выполнены только после твоего подтверждения.")
                                Spacer(Modifier.height(10.dp))
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                    Text("Telegram", color = uiNavy, fontWeight = FontWeight.Medium)
                                    Text("Есть в Telegram", color = Color(0xFF2E7D32), fontWeight = FontWeight.SemiBold)
                                }
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                    Text("WhatsApp", color = uiNavy)
                                    Text("Не удалось проверить", color = uiMuted, fontSize = 11.sp)
                                }
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                    Text("MAX", color = uiNavy)
                                    Text("Не удалось проверить", color = uiMuted, fontSize = 11.sp)
                                }
                            }
                        },
                        confirmButton = {
                            Column(verticalArrangement = Arrangement.spacedBy(9.dp)) {
                                OutlinedButton(onClick = {
                                    if (internationalNumber.isBlank()) Toast.makeText(context, "У этого контакта нет номера телефона.", Toast.LENGTH_LONG).show()
                                    else try {
                                        context.startActivity(Intent(Intent.ACTION_DIAL, Uri.parse("tel:" + Uri.encode(internationalNumber))))
                                        greetingPerson = null
                                    } catch (_: Exception) { Toast.makeText(context, "Не удалось открыть приложение для звонка.", Toast.LENGTH_LONG).show() }
                                }, modifier = Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large,
                                    border = androidx.compose.foundation.BorderStroke(1.dp, uiBlue),
                                    colors = ButtonDefaults.outlinedButtonColors(contentColor = uiBlue)) {
                                    Text("Позвонить", fontWeight = FontWeight.SemiBold)
                                }
                                OutlinedButton(onClick = {
                                    greetingPerson = null
                                    if (digits.isBlank()) Toast.makeText(context, "У этого контакта нет номера телефона.", Toast.LENGTH_LONG).show()
                                    else try { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("tg://resolve?phone=" + digits))) }
                                    catch (_: Exception) { Toast.makeText(context, "Не удалось открыть Telegram. Найди контакт вручную.", Toast.LENGTH_LONG).show() }
                                }, modifier = Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large,
                                    border = androidx.compose.foundation.BorderStroke(1.dp, uiBlue),
                                    colors = ButtonDefaults.outlinedButtonColors(contentColor = uiBlue)) {
                                    Text("Открыть Telegram", fontWeight = FontWeight.SemiBold)
                                }
                                OutlinedButton(onClick = {
                                    greetingPerson = null
                                    if (digits.isBlank()) Toast.makeText(context, "У этого контакта нет номера телефона.", Toast.LENGTH_LONG).show()
                                    else try { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://wa.me/" + digits))) }
                                    catch (_: Exception) { Toast.makeText(context, "Не удалось открыть WhatsApp.", Toast.LENGTH_LONG).show() }
                                }, modifier = Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large,
                                    border = androidx.compose.foundation.BorderStroke(1.dp, uiBlue),
                                    colors = ButtonDefaults.outlinedButtonColors(contentColor = uiBlue)) {
                                    Text("Открыть WhatsApp", fontWeight = FontWeight.SemiBold)
                                }
                                OutlinedButton(onClick = {
                                    greetingPerson = null
                                    val clipboard = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as ClipboardManager
                                    clipboard.setPrimaryClip(ClipData.newPlainText("Номер контакта", person.phone))
                                    val launch = context.packageManager.getLaunchIntentForPackage("ru.oneme.app")
                                    if (launch != null) {
                                        context.startActivity(launch)
                                        Toast.makeText(context, "Номер скопирован. Найди контакт в MAX.", Toast.LENGTH_LONG).show()
                                    } else Toast.makeText(context, "MAX не установлен. Номер скопирован: " + person.phone, Toast.LENGTH_LONG).show()
                                }, modifier = Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large,
                                    border = androidx.compose.foundation.BorderStroke(1.dp, uiBlue),
                                    colors = ButtonDefaults.outlinedButtonColors(contentColor = uiBlue)) {
                                    Text("Открыть MAX", fontWeight = FontWeight.SemiBold)
                                }
                                OutlinedButton(onClick = {
                                    greetingPerson = null
                                    if (digits.isBlank()) Toast.makeText(context, "У этого контакта нет номера телефона.", Toast.LENGTH_LONG).show()
                                    else try { context.startActivity(Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:" + Uri.encode(internationalNumber)))) }
                                    catch (_: Exception) { Toast.makeText(context, "Не удалось открыть приложение SMS.", Toast.LENGTH_LONG).show() }
                                }, modifier = Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large,
                                    border = androidx.compose.foundation.BorderStroke(1.dp, uiBlue),
                                    colors = ButtonDefaults.outlinedButtonColors(contentColor = uiBlue)) {
                                    Text("СМС", fontWeight = FontWeight.SemiBold)
                                }
                                Spacer(Modifier.height(4.dp))
                                TextButton(onClick = { greetingPerson = null }, modifier = Modifier.fillMaxWidth()) {
                                    Text("Отмена", color = uiMuted, fontWeight = FontWeight.Medium)
                                }
                            }
                        },
                        dismissButton = {}
                    )
                }
                Text(
                    "Сопоставление выполняется по международному номеру телефона. Существующие даты рождения не перезаписываются. Скрытые в Telegram данные получить нельзя.",
                    color = uiMuted,
                    fontSize = 9.sp,
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                    modifier = Modifier.fillMaxWidth().padding(top = 12.dp, bottom = 8.dp)
                )
                }
            }
            val menuInteraction = remember { MutableInteractionSource() }
            val menuPressed by menuInteraction.collectIsPressedAsState()
            val menuAlpha by animateFloatAsState(if (menuPressed) 1f else 0.16f, label = "menuAlpha")
            val menuOffset by animateDpAsState(if (menuPressed) 0.dp else if (menuSide == "left") (-18).dp else 18.dp, label = "menuOffset")
            Box(Modifier.align(if (menuSide == "right") androidx.compose.ui.Alignment.CenterEnd else androidx.compose.ui.Alignment.CenterStart)) {
                Surface(
                    modifier = Modifier
                        .offset(x = menuOffset)
                        .width(66.dp)
                        .height(138.dp)
                        .alpha(menuAlpha)
                        .clickable(interactionSource = menuInteraction, indication = null) { menuExpanded = true },
                    color = uiBlue,
                    shape = if (menuSide == "right") RoundedCornerShape(topStart = 30.dp, bottomStart = 30.dp) else RoundedCornerShape(topEnd = 30.dp, bottomEnd = 30.dp),
                    shadowElevation = if (menuPressed) 12.dp else 0.dp,
                    tonalElevation = 0.dp
                ) {
                    Column(
                        modifier = Modifier.fillMaxSize().padding(start = 7.dp, end = 5.dp),
                        horizontalAlignment = androidx.compose.ui.Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center
                    ) {
                        Icon(imageVector = androidx.compose.material.icons.Icons.Default.Menu, contentDescription = "Открыть меню", tint = Color.White, modifier = Modifier.size(30.dp))
                        Spacer(Modifier.height(7.dp))
                        Text("МЕНЮ", color = Color.White, fontSize = 10.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                        Spacer(Modifier.height(5.dp))
                        Icon(imageVector = androidx.compose.material.icons.Icons.Default.ChevronRight, contentDescription = null, tint = Color.White.copy(alpha = 0.9f), modifier = Modifier.size(19.dp))
                    }
                }
            }
            if (menuExpanded) {
                ModalBottomSheet(
                    onDismissRequest = { menuExpanded = false },
                    sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
                    containerColor = uiCard,
                    contentColor = uiNavy
                ) {
                    Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(bottom = 20.dp)) {
                        Text("МЕНЮ", color = uiMuted, fontSize = 12.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp))
                        listOf(
                            "✦" to ("Ближайшие дни рождения" to "birthdays"),
                            "⌂" to ("Синхронизация" to "sync"),
                            "☷" to ("Инструкция" to "guide"),
                            "⚙" to ("Настройки" to "settings"),
                            "ⓘ" to ("О приложении" to "about")
                        ).forEach { (symbol, entry) ->
                            val (label, page) = entry
                            val isCurrentPage = activePage == page
                            Surface(
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 22.dp, vertical = 5.dp)
                                    .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {
                                        activePage = page
                                        menuExpanded = false
                                    },
                                shape = RoundedCornerShape(16.dp),
                                color = if (isCurrentPage) uiBlue.copy(alpha = if (darkTheme) 0.28f else 0.12f) else uiCard,
                                border = androidx.compose.foundation.BorderStroke(
                                    if (isCurrentPage) 1.6.dp else 1.dp,
                                    if (isCurrentPage) uiBlue else uiBlue.copy(alpha = 0.42f)
                                ),
                                shadowElevation = if (isCurrentPage) 0.dp else 2.dp
                            ) {
                                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
                                    Text(symbol, color = uiBlue, fontSize = 20.sp, fontWeight = FontWeight.Bold)
                                    Spacer(Modifier.width(12.dp))
                                    Text(label, color = uiNavy, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                                }
                            }
                        }
                    }
                }
            }
            }
        }
    }
}

@Composable
private fun HooliAuthorLogo(modifier: Modifier = Modifier, dark: Boolean = false) {
    Image(
        painter = painterResource(id = if (dark) R.drawable.hooli_logo_white else R.drawable.hooli_logo),
        contentDescription = "HooliLab",
        modifier = modifier,
        contentScale = ContentScale.Fit
    )
}

@Composable
private fun BlueSegmentedProgressBar(progress: Int, animated: Boolean, modifier: Modifier = Modifier) {
    val transition = rememberInfiniteTransition(label = "blueProgress")
    val phase by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(animation = tween(1150, easing = LinearEasing)),
        label = "blueSegments"
    )
    Canvas(
        modifier.fillMaxWidth()
            .height(22.dp)
            // Clip moving segments to the rounded track, not the rectangular canvas.
            .clip(RoundedCornerShape(percent = 50))
    ) {
        drawRoundRect(color = Color(0xFFE8EDF5), cornerRadius = CornerRadius(size.height / 2f))
        if (animated) {
            val segmentWidth = size.width * 0.045f
            val gap = size.width * 0.018f
            val travel = size.width + segmentWidth
            val fadeDistance = segmentWidth * 0.85f
            repeat(3) { index ->
                val x = ((phase * travel + index * (segmentWidth + gap)) % travel) - segmentWidth
                // Segments fade in only after entering the track and fade out before leaving it.
                val enterAlpha = ((x + segmentWidth) / fadeDistance).coerceIn(0f, 1f)
                val exitAlpha = ((size.width - x) / fadeDistance).coerceIn(0f, 1f)
                val edgeAlpha = minOf(enterAlpha, exitAlpha)
                drawRoundRect(
                    color = Color(0xFF1685F8).copy(alpha = edgeAlpha),
                    topLeft = Offset(x, 2.dp.toPx()),
                    size = Size(segmentWidth, size.height - 4.dp.toPx()),
                    cornerRadius = CornerRadius(5.dp.toPx())
                )
            }
        } else {
            drawRoundRect(
                color = Color(0xFF1685F8),
                size = Size(size.width * (progress.coerceIn(0, 100) / 100f), size.height),
                cornerRadius = CornerRadius(size.height / 2f)
            )
        }
    }
}

private fun formatDuration(milliseconds: Long): String {
    val totalSeconds = (milliseconds / 1000L).coerceAtLeast(1L)
    val minutes = totalSeconds / 60L
    val seconds = totalSeconds % 60L
    return if (minutes > 0) "$minutes мин $seconds сек" else "$seconds сек"
}

@Composable
private fun Modifier.flowingBorder(
    shape: androidx.compose.ui.graphics.Shape = RoundedCornerShape(24.dp)
): Modifier {
    val transition = rememberInfiniteTransition(label = "flowing-border")
    val shift by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 2200, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "flowing-border-shift"
    )
    val brush = Brush.linearGradient(
        colors = listOf(Color(0xFF2457A6), Color(0xFF8CC8FF), Color.White, Color(0xFF2457A6)),
        start = androidx.compose.ui.geometry.Offset(shift * 420f, 0f),
        end = androidx.compose.ui.geometry.Offset(shift * 420f + 220f, 220f)
    )
    return this.border(BorderStroke(1.4.dp, brush), shape)
}

private fun normalizeRussianPhoneInput(input: String): String {
    val digits = input.filter { it.isDigit() }
    val nationalDigits = when {
        digits.startsWith("7") -> digits.drop(1)
        digits.startsWith("8") -> digits.drop(1)
        else -> digits
    }.take(10)
    return "+7$nationalDigits"
}

private fun nextBirthdayDate(birthday: LocalDate): LocalDate {
    val today = LocalDate.now()
    fun inYear(year: Int): LocalDate = try {
        LocalDate.of(year, birthday.monthValue, birthday.dayOfMonth)
    } catch (_: Exception) {
        LocalDate.of(year, 2, 28)
    }
    var next = inYear(today.year)
    if (next.isBefore(today)) next = inYear(today.year + 1)
    return next
}