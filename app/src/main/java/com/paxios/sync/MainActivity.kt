package com.paxios.sync

import android.Manifest
import android.content.ContentValues
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.CalendarContract
import android.provider.ContactsContract
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import java.io.BufferedReader
import java.io.InputStreamReader
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.Locale

private val Navy = Color(0xFF173F75)
private val Blue = Color(0xFF2457A6)
private val Pale = Color(0xFFF4F7FC)
private val Muted = Color(0xFF66748A)

data class Birthday(val name: String, val date: LocalDate, val phone: String = "")

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            PeopleSyncScreen(
                importCsv = ::readCsv,
                sync = ::syncBirthdays,
                hasPermissions = ::hasPermissions,
                loadCredentials = { TelegramCredentialsStore.load(this) },
                saveCredentials = { id, hash -> TelegramCredentialsStore.save(this, id, hash) }
            )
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

    private fun readCsv(uri: Uri): List<Birthday> {
        val text = contentResolver.openInputStream(uri)?.use {
            BufferedReader(InputStreamReader(it, Charsets.UTF_8)).readText()
        } ?: return emptyList()
        return text.lineSequence().drop(1).mapNotNull { line ->
            val cells = line.trim().split(',')
            if (cells.size < 2) return@mapNotNull null
            val name = cells[0].trim().trim('"')
            val rawDate = cells[1].trim().trim('"').replace('-', '.').replace('/', '.')
            val parts = rawDate.split('.')
            try {
                val date = when (parts.size) {
                    2 -> LocalDate.of(2000, parts[1].toInt(), parts[0].toInt())
                    3 -> LocalDate.of(parts[2].toInt(), parts[1].toInt(), parts[0].toInt())
                    else -> null
                } ?: return@mapNotNull null
                if (name.isBlank()) null else Birthday(name, date, cells.getOrNull(2)?.trim().orEmpty())
            } catch (_: Exception) { null }
        }.distinctBy { "${normalize(it.name)}-${it.date.monthValue}-${it.date.dayOfMonth}" }.toList()
    }

    private fun syncBirthdays(entries: List<Birthday>, createCalendar: Boolean): String {
        var contactsAdded = 0
        var contactsSkipped = 0
        var eventsAdded = 0
        var eventsSkipped = 0
        var contactsNotFound = 0
        entries.forEach { birthday ->
            val rawId = findUniqueRawContact(birthday)
            if (rawId == null) {
                contactsNotFound++
            } else {
                if (saveContactBirthday(rawId, birthday)) contactsAdded++ else contactsSkipped++
                if (createCalendar) {
                    if (saveCalendarBirthday(birthday)) eventsAdded++ else eventsSkipped++
                }
            }
        }
        return "Контакты: добавлено $contactsAdded, пропущено $contactsSkipped. Не найдено однозначного совпадения: $contactsNotFound. Календарь: создано $eventsAdded, пропущено $eventsSkipped."
    }

    private fun findUniqueRawContact(birthday: Birthday): Long? {
        val matches = mutableSetOf<Long>()
        if (birthday.phone.isNotBlank()) {
            contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                arrayOf(ContactsContract.CommonDataKinds.Phone.RAW_CONTACT_ID, ContactsContract.CommonDataKinds.Phone.NUMBER),
                null, null, null
            )?.use { cursor ->
                val rawCol = cursor.getColumnIndexOrThrow(ContactsContract.CommonDataKinds.Phone.RAW_CONTACT_ID)
                val phoneCol = cursor.getColumnIndexOrThrow(ContactsContract.CommonDataKinds.Phone.NUMBER)
                while (cursor.moveToNext()) {
                    if (normalizePhone(cursor.getString(phoneCol).orEmpty()) == birthday.phone) matches.add(cursor.getLong(rawCol))
                }
            }
            if (matches.size == 1) return matches.first()
            return null
        }
        contentResolver.query(
            ContactsContract.Contacts.CONTENT_URI,
            arrayOf(ContactsContract.Contacts._ID, ContactsContract.Contacts.DISPLAY_NAME),
            null, null, null
        )?.use { cursor ->
            val idCol = cursor.getColumnIndexOrThrow(ContactsContract.Contacts._ID)
            val nameCol = cursor.getColumnIndexOrThrow(ContactsContract.Contacts.DISPLAY_NAME)
            while (cursor.moveToNext()) {
                if (normalize(cursor.getString(nameCol) ?: "") == normalize(birthday.name)) {
                    val contactId = cursor.getLong(idCol)
                    contentResolver.query(
                        ContactsContract.RawContacts.CONTENT_URI,
                        arrayOf(ContactsContract.RawContacts._ID),
                        "${ContactsContract.RawContacts.CONTACT_ID}=? AND ${ContactsContract.RawContacts.DELETED}=0",
                        arrayOf(contactId.toString()), null
                    )?.use { raw -> while (raw.moveToNext()) matches.add(raw.getLong(0)) }
                }
            }
        }
        return matches.singleOrNull()
    }

    private fun normalizePhone(value: String): String = try {
        val util = com.google.i18n.phonenumbers.PhoneNumberUtil.getInstance()
        val number = util.parse(value, Locale.getDefault().country.ifBlank { "RU" })
        if (util.isValidNumber(number)) util.format(number, com.google.i18n.phonenumbers.PhoneNumberUtil.PhoneNumberFormat.E164) else ""
    } catch (_: Exception) { "" }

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

    private fun saveCalendarBirthday(birthday: Birthday): Boolean {
        val calendars = contentResolver.query(
            CalendarContract.Calendars.CONTENT_URI,
            arrayOf(CalendarContract.Calendars._ID),
            "${CalendarContract.Calendars.VISIBLE}=1 AND ${CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL}>=?",
            arrayOf(CalendarContract.Calendars.CAL_ACCESS_CONTRIBUTOR.toString()), null
        ) ?: return false
        val calendarId = calendars.use { if (it.moveToFirst()) it.getLong(0) else null } ?: return false
        val marker = "PeopleSync:" + normalize(birthday.name) + ":" + if (birthday.phone.isNotBlank()) birthday.phone else birthday.date.monthValue.toString() + "-" + birthday.date.dayOfMonth
        contentResolver.query(CalendarContract.Events.CONTENT_URI, arrayOf(CalendarContract.Events._ID),
            "${CalendarContract.Events.DESCRIPTION}=?", arrayOf(marker), null)?.use {
            if (it.moveToFirst()) return false
        }
        var date = LocalDate.of(LocalDate.now().year, birthday.date.monthValue, birthday.date.dayOfMonth)
        if (date.isBefore(LocalDate.now())) date = date.plusYears(1)
        val start = date.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
        val end = date.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
        val values = ContentValues().apply {
            put(CalendarContract.Events.CALENDAR_ID, calendarId)
            put(CalendarContract.Events.TITLE, "День рождения: ${birthday.name}")
            put(CalendarContract.Events.DESCRIPTION, marker)
            put(CalendarContract.Events.DTSTART, start)
            put(CalendarContract.Events.DTEND, end)
            put(CalendarContract.Events.ALL_DAY, 1)
            put(CalendarContract.Events.EVENT_TIMEZONE, "UTC")
            put(CalendarContract.Events.RRULE, "FREQ=YEARLY")
        }
        val eventUri = contentResolver.insert(CalendarContract.Events.CONTENT_URI, values) ?: return false
        val eventId = eventUri.lastPathSegment?.toLongOrNull() ?: return false
        contentResolver.insert(CalendarContract.Reminders.CONTENT_URI, ContentValues().apply {
            put(CalendarContract.Reminders.EVENT_ID, eventId)
            put(CalendarContract.Reminders.MINUTES, 1440)
            put(CalendarContract.Reminders.METHOD, CalendarContract.Reminders.METHOD_ALERT)
        })
        return true
    }
}

private fun normalize(value: String) = value.lowercase(Locale.ROOT).replace(Regex("[^\\p{L}\\p{N}]"), "")

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PeopleSyncScreen(
    importCsv: (Uri) -> List<Birthday>,
    sync: (List<Birthday>, Boolean) -> String,
    hasPermissions: (Boolean) -> Boolean,
    loadCredentials: () -> Pair<String, String>?,
    saveCredentials: (String, String) -> Boolean
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val telegramManager = remember { TelegramManager(context) }
    androidx.compose.runtime.DisposableEffect(telegramManager) {
        onDispose { telegramManager.close() }
    }
    val entries = remember { mutableStateListOf<Birthday>() }
    var name by remember { mutableStateOf("") }
    var day by remember { mutableStateOf("") }
    var month by remember { mutableStateOf("") }
    var status by remember { mutableStateOf("Добавьте даты вручную или загрузите таблицу CSV.") }
    var report by remember { mutableStateOf("") }
    val savedCredentials = remember { loadCredentials() }
    var apiId by remember { mutableStateOf(savedCredentials?.first.orEmpty()) }
    var apiHash by remember { mutableStateOf(savedCredentials?.second.orEmpty()) }
    var credentialsStatus by remember { mutableStateOf(if (savedCredentials != null) "Ключи сохранены на этом устройстве." else "Введите ключи Telegram, полученные на my.telegram.org.") }
    var telegramPhone by remember { mutableStateOf("") }
    var telegramInput by remember { mutableStateOf("") }
    var telegramStatus by remember { mutableStateOf("Для начала введите ключи API и номер телефона.") }
    var createCalendarReminders by remember { mutableStateOf(false) }
    LaunchedEffect(savedCredentials) {
        if (savedCredentials != null) {
            telegramManager.start(savedCredentials.first, savedCredentials.second, "") { message ->
                mainHandler.post { telegramStatus = message }
            }
        }
    }
    val mainHandler = remember { Handler(Looper.getMainLooper()) }
    val contactsPermissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) telegramManager.scanPhonebook { found, message ->
            mainHandler.post { entries.clear(); entries.addAll(found); status = message; report = "" }
        } else telegramStatus = "Для сканирования нужна возможность читать контакты телефона."
    }

    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        if (result.values.all { it } && entries.isNotEmpty()) report = sync(entries.toList(), createCalendarReminders)
        else status = "Необходимы выбранные разрешения на работу с контактами и календарём телефона."
    }
    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            val imported = importCsv(uri)
            entries.clear()
            entries.addAll(imported)
            status = "Загружено дат: ${imported.size}. Проверьте список перед переносом."
            report = ""
        }
    }

    MaterialTheme(colorScheme = lightColorScheme(primary = Blue, background = Pale)) {
        Scaffold(containerColor = Pale) { padding ->
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(padding).padding(18.dp)) {
                Text("People Sync", color = Navy, fontSize = 29.sp, fontWeight = FontWeight.Bold)
                Text("Телефонная книга · Календарь", color = Muted, fontSize = 13.sp)
                Spacer(Modifier.height(16.dp))
                Card(colors = CardDefaults.cardColors(containerColor = Color.White)) {
                    Column(Modifier.padding(16.dp)) {
                        Text("Подключение Telegram", color = Navy, fontWeight = FontWeight.SemiBold)
                        Text("Ключи API хранятся локально в зашифрованном виде. Не отправляйте их в чат и не публикуйте.", color = Muted, fontSize = 12.sp)
                        Spacer(Modifier.height(8.dp))
                        OutlinedTextField(value = apiId, onValueChange = { apiId = it.filter(Char::isDigit).take(12) },
                            label = { Text("api_id") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                        OutlinedTextField(value = apiHash, onValueChange = { apiHash = it.trim().take(128) },
                            label = { Text("api_hash") }, singleLine = true, visualTransformation = PasswordVisualTransformation(),
                            modifier = Modifier.fillMaxWidth())
                        Spacer(Modifier.height(8.dp))
                        Button(onClick = {
                            credentialsStatus = when {
                                apiId.isBlank() || apiHash.length < 20 -> "Проверьте api_id и api_hash."
                                saveCredentials(apiId, apiHash) -> "Ключи надёжно сохранены на этом устройстве."
                                else -> "Не удалось сохранить ключи. Проверьте доступность защищённого хранилища."
                            }
                        }, modifier = Modifier.fillMaxWidth()) { Text("Сохранить ключи на телефоне") }
                        Text(credentialsStatus, color = Muted, fontSize = 11.sp)
                        OutlinedTextField(value = telegramPhone, onValueChange = { telegramPhone = it },
                            label = { Text("Номер Telegram (+код страны)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                        Button(onClick = {
                            if (saveCredentials(apiId, apiHash)) {
                                telegramManager.start(apiId, apiHash, telegramPhone) { message -> mainHandler.post { telegramStatus = message } }
                            } else telegramStatus = "Сначала проверьте и сохраните ключи API."
                        }, modifier = Modifier.fillMaxWidth()) { Text("Подключить Telegram") }
                        OutlinedTextField(value = telegramInput, onValueChange = { telegramInput = it },
                            label = { Text("Код / пароль / email при запросе") }, singleLine = true,
                            visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth())
                        Button(onClick = {
                            telegramManager.submitAuthInput(telegramInput) { message -> mainHandler.post { telegramStatus = message } }
                            telegramInput = ""
                        }, modifier = Modifier.fillMaxWidth()) { Text("Продолжить авторизацию") }
                        Text(telegramStatus, color = Muted, fontSize = 11.sp)
                        Button(onClick = {
                            if (telegramManager.isAuthorized()) {
                                if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED) {
                                    status = "Синхронизируем телефонную книгу с Telegram…"
                                    telegramManager.scanPhonebook { found, message ->
                                        mainHandler.post { entries.clear(); entries.addAll(found); status = message; report = "" }
                                    }
                                } else contactsPermissionLauncher.launch(Manifest.permission.READ_CONTACTS)
                            } else if (apiId.isNotBlank() && apiHash.length >= 20) {
                                telegramManager.start(apiId, apiHash, telegramPhone) { message ->
                                    mainHandler.post { telegramStatus = message }
                                }
                                telegramStatus = "Восстанавливаем подключение Telegram…"
                            } else {
                                telegramStatus = "Сначала введите api_id, api_hash и номер телефона."
                            }
                        }, modifier = Modifier.fillMaxWidth()) {
                            Text("Синхронизировать Telegram и найти дни рождения")
                        }
                    }
                }
                Spacer(Modifier.height(12.dp))
                Card(colors = CardDefaults.cardColors(containerColor = Color.White)) {
                    Column(Modifier.padding(16.dp)) {
                        Text("Загрузка таблицы", color = Navy, fontWeight = FontWeight.SemiBold)
                        Text("Файл CSV: Имя, Дата рождения, Телефон. Дата указывается как ДД.ММ или ДД.ММ.ГГГГ.", color = Muted, fontSize = 12.sp)
                        Spacer(Modifier.height(8.dp))
                        Button(onClick = { filePicker.launch(arrayOf("text/*", "text/csv", "application/vnd.ms-excel")) },
                            modifier = Modifier.fillMaxWidth()) { Text("Выбрать файл CSV") }
                        Text("CSV остаётся резервным способом для дат, недоступных из-за настроек приватности Telegram.",
                            color = Muted, fontSize = 11.sp)
                    }
                }
                Spacer(Modifier.height(12.dp))
                Card(colors = CardDefaults.cardColors(containerColor = Color.White)) {
                    Column(Modifier.padding(16.dp)) {
                        Text("Добавить день рождения", color = Navy, fontWeight = FontWeight.SemiBold)
                        OutlinedTextField(value = name, onValueChange = { name = it }, label = { Text("Имя и фамилия") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(value = day, onValueChange = { day = it.filter(Char::isDigit).take(2) }, label = { Text("День") }, singleLine = true, modifier = Modifier.weight(1f))
                            OutlinedTextField(value = month, onValueChange = { month = it.filter(Char::isDigit).take(2) }, label = { Text("Месяц") }, singleLine = true, modifier = Modifier.weight(1f))
                        }
                        Button(onClick = {
                            try {
                                val d = day.toInt()
                                val m = month.toInt()
                                val date = LocalDate.of(2000, m, d)
                                if (name.isBlank()) throw IllegalArgumentException()
                                val item = Birthday(name.trim(), date)
                                if (entries.none { normalize(it.name) == normalize(item.name) && it.date.monthValue == m && it.date.dayOfMonth == d }) entries.add(item)
                                name = ""; day = ""; month = ""
                                status = "Дата добавлена в список."
                            } catch (_: Exception) { status = "Проверьте имя, день и месяц." }
                        }, modifier = Modifier.fillMaxWidth()) { Text("Добавить в список") }
                    }
                }
                Spacer(Modifier.height(12.dp))
                Text("Даты для переноса: ${entries.size}", color = Navy, fontWeight = FontWeight.SemiBold)
                Text(status, color = Muted, fontSize = 12.sp)
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    entries.forEach { item ->
                        Card(colors = CardDefaults.cardColors(containerColor = Color.White)) {
                            Row(Modifier.fillMaxWidth().padding(10.dp)) {
                                Column(Modifier.weight(1f)) {
                                    Text(item.name, color = Navy, fontWeight = FontWeight.Medium)
                                    Text(String.format(Locale.getDefault(), "%02d.%02d", item.date.dayOfMonth, item.date.monthValue), color = Muted, fontSize = 12.sp)
                                }
                                TextButton(onClick = { entries.remove(item) }) { Text("Удалить") }
                            }
                        }
                    }
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                    Checkbox(checked = createCalendarReminders, onCheckedChange = { createCalendarReminders = it })
                    Text("Создать ежегодные напоминания в календаре", color = Navy, fontSize = 12.sp)
                }
                Button(
                    enabled = entries.isNotEmpty(),
                    onClick = {
                        val perms = listOf(Manifest.permission.READ_CONTACTS, Manifest.permission.WRITE_CONTACTS,
                            Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR)
                        val required = if (createCalendarReminders) perms else perms.take(2)
                        if (hasPermissions(createCalendarReminders)) report = sync(entries.toList(), createCalendarReminders)
                        else permissionLauncher.launch(required.toTypedArray())
                    },
                    modifier = Modifier.fillMaxWidth()
                ) { Text("Перенести дни рождения в телефонную книгу") }
                if (report.isNotBlank()) Text(report, color = Navy, fontSize = 12.sp, modifier = Modifier.padding(top = 8.dp))
                Text("Telegram-сопоставление выполняется по международному номеру телефона. Даты добавляются только после проверки списка.",
                    color = Muted, fontSize = 10.sp, modifier = Modifier.padding(top = 8.dp))
            }
        }
    }
}
