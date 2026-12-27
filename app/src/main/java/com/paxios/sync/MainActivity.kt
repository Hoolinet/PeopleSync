package com.paxios.sync

import android.Manifest
import android.content.ContentValues
import android.content.pm.PackageManager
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
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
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
                sync = ::syncBirthdays,
                hasPermissions = ::hasPermissions,
                loadCredentials = { TelegramCredentialsStore.load(this) },
                saveCredentials = { id, hash -> TelegramCredentialsStore.save(this, id, hash) },
                loadPhone = { TelegramCredentialsStore.loadPhone(this) },
                savePhone = { phone -> TelegramCredentialsStore.savePhone(this, phone) },
                isRemembered = { TelegramCredentialsStore.isRemembered(this) },
                setRemembered = { value -> TelegramCredentialsStore.setRemembered(this, value) },
                clearCredentials = { TelegramCredentialsStore.clear(this) }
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

    private fun syncBirthdays(entries: List<Birthday>, createCalendar: Boolean, progress: (Int) -> Unit = {}): String {
        var contactsAdded = 0
        var contactsSkipped = 0
        var eventsAdded = 0
        var eventsSkipped = 0
        var contactsNotFound = 0
        entries.forEachIndexed { index, birthday ->
            progress(((index + 1) * 100 / entries.size.coerceAtLeast(1)).coerceIn(1, 100))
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
        val zone = ZoneId.systemDefault()
        val start = date.atTime(9, 0).atZone(zone).toInstant().toEpochMilli()
        val end = date.atTime(10, 0).atZone(zone).toInstant().toEpochMilli()
        val values = ContentValues().apply {
            put(CalendarContract.Events.CALENDAR_ID, calendarId)
            put(CalendarContract.Events.TITLE, "День рождения: ${birthday.name}")
            put(CalendarContract.Events.DESCRIPTION, marker)
            put(CalendarContract.Events.DTSTART, start)
            put(CalendarContract.Events.DTEND, end)
            put(CalendarContract.Events.ALL_DAY, 0)
            put(CalendarContract.Events.EVENT_TIMEZONE, zone.id)
            put(CalendarContract.Events.RRULE, "FREQ=YEARLY")
        }
        val eventUri = contentResolver.insert(CalendarContract.Events.CONTENT_URI, values) ?: return false
        val eventId = eventUri.lastPathSegment?.toLongOrNull() ?: return false
        contentResolver.insert(CalendarContract.Reminders.CONTENT_URI, ContentValues().apply {
            put(CalendarContract.Reminders.EVENT_ID, eventId)
            put(CalendarContract.Reminders.MINUTES, 0)
            put(CalendarContract.Reminders.METHOD, CalendarContract.Reminders.METHOD_ALERT)
        })
        return true
    }
}

private fun normalize(value: String) = value.lowercase(Locale.ROOT).replace(Regex("[^\\p{L}\\p{N}]"), "")

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PeopleSyncScreen(
    sync: (List<Birthday>, Boolean, (Int) -> Unit) -> String,
    hasPermissions: (Boolean) -> Boolean,
    loadCredentials: () -> Pair<String, String>?,
    saveCredentials: (String, String) -> Boolean,
    loadPhone: () -> String,
    savePhone: (String) -> Boolean,
    isRemembered: () -> Boolean,
    setRemembered: (Boolean) -> Unit,
    clearCredentials: () -> Unit
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val telegramManager = remember { TelegramManager(context) }
    androidx.compose.runtime.DisposableEffect(telegramManager) {
        onDispose { telegramManager.close() }
    }
    var status by remember { mutableStateOf("Подключите Telegram, затем запустите синхронизацию.") }
    var report by remember { mutableStateOf("") }
    var pendingBirthdays by remember { mutableStateOf<List<Birthday>>(emptyList()) }
    var birthdaysImported by remember { mutableStateOf(false) }
    var calendarOfferVisible by remember { mutableStateOf(false) }
    var scanning by remember { mutableStateOf(false) }
    var scanProgress by remember { mutableIntStateOf(0) }
    var scanProgressText by remember { mutableStateOf("Ожидание запуска…") }
    var importing by remember { mutableStateOf(false) }
    var importProgress by remember { mutableIntStateOf(0) }
    var importResult by remember { mutableStateOf("") }
    var activePage by remember { mutableStateOf("sync") }
    var menuExpanded by remember { mutableStateOf(false) }
    val savedCredentials = remember { loadCredentials() }
    var apiId by remember { mutableStateOf(savedCredentials?.first.orEmpty()) }
    var apiHash by remember { mutableStateOf(savedCredentials?.second.orEmpty()) }
    var credentialsStatus by remember { mutableStateOf(if (savedCredentials != null) "Ключи сохранены на этом устройстве." else "Введите ключи Telegram, полученные на my.telegram.org.") }
    var telegramPhone by remember { mutableStateOf(loadPhone()) }
    var rememberMe by remember { mutableStateOf(isRemembered()) }
    var editingCredentials by remember { mutableStateOf(false) }
    var telegramInput by remember { mutableStateOf("") }
    var telegramStatus by remember { mutableStateOf("Для начала введите ключи API и номер телефона.") }
    val mainHandler = remember { Handler(Looper.getMainLooper()) }
    LaunchedEffect(savedCredentials) {
        if (savedCredentials != null) {
            if (rememberMe) telegramManager.start(savedCredentials.first, savedCredentials.second, loadPhone()) { message ->
                mainHandler.post { telegramStatus = message }
            }
        }
    }
    fun performTelegramScan() {
        if (!telegramManager.isAuthorized()) { telegramStatus = "Сначала подключите Telegram."; return }
        scanning = true
        scanProgress = 0
        scanProgressText = "Подготовка…"
        status = "Сканируем телефонную книгу и ищем совпадения в Telegram…"
        telegramManager.scanPhonebook(onResult = { found, message ->
            mainHandler.post {
                scanning = false
                scanProgress = 100
                scanProgressText = "Готово"
                status = message
                pendingBirthdays = found
                birthdaysImported = false
                calendarOfferVisible = false
                report = if (found.isEmpty()) "Найдено дат рождения: 0." else "Найдено дат рождения: ${found.size}. Нажмите кнопку переноса в телефонную книгу."
                if (found.isNotEmpty()) status = message
            }
        }, onProgress = { percent, message ->
            mainHandler.post { scanProgress = percent; scanProgressText = message }
        })
    }
    val contactsPermissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        if (result[Manifest.permission.READ_CONTACTS] == true && result[Manifest.permission.WRITE_CONTACTS] == true) performTelegramScan()
        else { scanning = false; status = "Для синхронизации нужны разрешения на чтение и запись контактов." }
    }

    val calendarPermissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        if (result[Manifest.permission.READ_CALENDAR] == true && result[Manifest.permission.WRITE_CALENDAR] == true) {
            report = sync(pendingBirthdays, true) { } + " Напоминания добавлены в календарь."
            calendarOfferVisible = false
        } else status = "Для создания напоминаний нужно разрешить доступ к календарю."
    }
    MaterialTheme(colorScheme = lightColorScheme(primary = Blue, background = Pale)) {
        Scaffold(containerColor = Pale) { padding ->
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(padding).padding(18.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                    Column {
                        Text("People Sync", color = Navy, fontSize = 29.sp, fontWeight = FontWeight.Bold)
                        Text("Телефонная книга · Календарь", color = Muted, fontSize = 13.sp)
                    }
                    Box {
                        TextButton(onClick = { menuExpanded = true }) { Text("☰ Меню") }
                        DropdownMenu(expanded = menuExpanded, onDismissRequest = { menuExpanded = false }) {
                            DropdownMenuItem(text = { Text("Синхронизация") }, onClick = { activePage = "sync"; menuExpanded = false })
                            DropdownMenuItem(text = { Text("Ближайшие дни рождения") }, onClick = { activePage = "birthdays"; menuExpanded = false })
                        }
                    }
                }
                Spacer(Modifier.height(16.dp))
                if (activePage == "sync") {
                Card(colors = CardDefaults.cardColors(containerColor = Color.White)) {
                    Column(Modifier.padding(16.dp)) {
                        Text("Подключение Telegram", color = Navy, fontWeight = FontWeight.SemiBold)
                        Text("Ключи API хранятся локально в зашифрованном виде. Не отправляйте их в чат и не публикуйте.", color = Muted, fontSize = 12.sp)
                        Spacer(Modifier.height(8.dp))
                        val connected = telegramStatus.startsWith("Telegram подключён")
                        if (rememberMe && connected && !editingCredentials) {
                            Text("Вы подключены к Telegram. Данные для входа сохранены на этом устройстве.", color = Muted, fontSize = 12.sp)
                            Button(onClick = { editingCredentials = true }, modifier = Modifier.fillMaxWidth()) { Text("Изменить данные подключения") }
                        } else {
                            OutlinedTextField(value = apiId, onValueChange = { apiId = it.filter(Char::isDigit).take(12) }, label = { Text("api_id") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                            OutlinedTextField(value = apiHash, onValueChange = { apiHash = it.trim().take(128) }, label = { Text("api_hash") }, singleLine = true, visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth())
                            Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                                Checkbox(checked = rememberMe, onCheckedChange = { value -> rememberMe = value; if (!value) { clearCredentials(); setRemembered(false) } })
                                Text("Запомнить меня на этом телефоне", color = Navy, fontSize = 12.sp)
                            }
                            Button(onClick = {
                                credentialsStatus = when {
                                    apiId.isBlank() || apiHash.length < 20 -> "Проверьте api_id и api_hash."
                                    rememberMe && saveCredentials(apiId, apiHash) -> "Ключи надёжно сохранены на этом устройстве."
                                    !rememberMe -> "Включите «Запомнить меня», чтобы сохранить ключи на телефоне."
                                    else -> "Не удалось сохранить ключи. Проверьте защищённое хранилище."
                                }
                            }, modifier = Modifier.fillMaxWidth()) { Text("Сохранить ключи на телефоне") }
                            Text(credentialsStatus, color = Muted, fontSize = 11.sp)
                            OutlinedTextField(value = telegramPhone, onValueChange = { telegramPhone = it }, label = { Text("Номер Telegram (+код страны)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                            Button(onClick = {
                                if (apiId.isBlank() || apiHash.length < 20 || telegramPhone.isBlank()) {
                                    telegramStatus = "Введите api_id, api_hash и номер телефона."
                                } else if ((!rememberMe || (saveCredentials(apiId, apiHash) && savePhone(telegramPhone)))) {
                                    if (rememberMe) setRemembered(true) else { clearCredentials(); setRemembered(false) }
                                    telegramManager.start(apiId, apiHash, telegramPhone) { message -> mainHandler.post { telegramStatus = message } }
                                    editingCredentials = false
                                } else telegramStatus = "Не удалось сохранить данные подключения."
                            }, modifier = Modifier.fillMaxWidth()) { Text("Подключить Telegram") }
                        }
                        val authInputNeeded = !connected && (telegramStatus.contains("Введите код") || telegramStatus.contains("Введите пароль") || telegramStatus.contains("адрес электронной") || telegramStatus.contains("Введите значение"))
                        if (authInputNeeded) {
                            OutlinedTextField(value = telegramInput, onValueChange = { telegramInput = it }, label = { Text("Код / пароль / email при запросе") }, singleLine = true, visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth())
                            Button(onClick = {
                                telegramManager.submitAuthInput(telegramInput) { message -> mainHandler.post { telegramStatus = message } }
                                telegramInput = ""
                            }, modifier = Modifier.fillMaxWidth()) { Text("Продолжить авторизацию") }
                        }
                        Text(telegramStatus, color = Muted, fontSize = 11.sp)
                        if (editingCredentials) TextButton(onClick = { editingCredentials = false }, modifier = Modifier.fillMaxWidth()) { Text("Отмена") }


                    }
                }
                Spacer(Modifier.height(16.dp))
                Card(colors = CardDefaults.cardColors(containerColor = Color.White)) {
                    Column(Modifier.fillMaxWidth().padding(16.dp)) {
                        Text("Автоматическая синхронизация", color = Navy, fontWeight = FontWeight.SemiBold)
                        Text("People Sync проверит номера в телефонной книге, сравнит их с контактами Telegram и перенесёт доступные даты рождения в соответствующие контакты.", color = Muted, fontSize = 13.sp)
                        Spacer(Modifier.height(12.dp))
                        Button(enabled = !scanning, onClick = {
                            val permissions = arrayOf(Manifest.permission.READ_CONTACTS, Manifest.permission.WRITE_CONTACTS)
                            if (permissions.all { ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED }) performTelegramScan()
                            else contactsPermissionLauncher.launch(permissions)
                        }, modifier = Modifier.fillMaxWidth()) {
                            Text(if (scanning) "Сканирование · $scanProgress%" else "Сканировать и синхронизировать")
                        }
                        if (scanning) {
                            LinearProgressIndicator(progress = { scanProgress / 100f }, modifier = Modifier.fillMaxWidth().padding(top = 8.dp))
                            Text("$scanProgress% · $scanProgressText", color = Blue, fontSize = 12.sp, modifier = Modifier.padding(top = 8.dp))
                        }
                        if (status.isNotBlank()) Text(status, color = Muted, fontSize = 12.sp, modifier = Modifier.padding(top = 10.dp))
                        if (report.isNotBlank()) Text(report, color = Navy, fontSize = 13.sp, modifier = Modifier.padding(top = 8.dp))
                        if (pendingBirthdays.isNotEmpty() && !birthdaysImported) {
                            Text("Найдено дат рождения: ${pendingBirthdays.size}", color = Navy, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 12.dp))
                            Button(enabled = !importing, onClick = {
    importing = true; importProgress = 0; importResult = ""
    Thread {
        val resultText = sync(pendingBirthdays, false) { value -> mainHandler.post { importProgress = value } }
        mainHandler.post {
            importing = false; importProgress = 100; birthdaysImported = true; calendarOfferVisible = true
            importResult = resultText; report = "Перенос завершён. " + resultText
        }
    }.start()
}, modifier = Modifier.fillMaxWidth()) { Text(if (importing) "Добавление · " + importProgress + "%" else "Добавить дни рождения в телефонную книгу") }
if (importing || birthdaysImported) {
    LinearProgressIndicator(progress = { importProgress / 100f }, modifier = Modifier.fillMaxWidth().padding(top = 8.dp))
    Text(importProgress.toString() + "% · " + if (importing) "Добавление" else "Готово", color = Blue, fontSize = 12.sp)
}
if (importResult.isNotBlank()) Text(importResult, color = Navy, fontSize = 12.sp)
                        }
                        if (calendarOfferVisible && birthdaysImported) {
                            Text("Создать ежегодные напоминания в календаре для найденных дней рождения?", color = Navy, fontSize = 13.sp, modifier = Modifier.padding(top = 12.dp))
                            Button(onClick = {
                                val permissions = arrayOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR)
                                if (permissions.all { ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED }) { report = sync(pendingBirthdays, true) { } + " Напоминания добавлены в календарь."; calendarOfferVisible = false }
                                else calendarPermissionLauncher.launch(permissions)
                            }, modifier = Modifier.fillMaxWidth()) { Text("Создать напоминания в календаре") }
                            TextButton(onClick = { calendarOfferVisible = false }, modifier = Modifier.fillMaxWidth()) { Text("Не сейчас") }
                        }
                    }
                }
                } else {
                    Card(colors = CardDefaults.cardColors(containerColor = Color.White)) {
                        Column(Modifier.fillMaxWidth().padding(16.dp)) {
                            Text("Ближайшие дни рождения", color = Navy, fontSize = 19.sp, fontWeight = FontWeight.Bold)
                            Spacer(Modifier.height(8.dp))
                            if (pendingBirthdays.isEmpty()) Text("Сначала выполните сканирование Telegram.", color = Muted)
                            pendingBirthdays.sortedBy { nextBirthdayDate(it.date).toEpochDay() }.forEach { person ->
                                val next = nextBirthdayDate(person.date)
                                Column(Modifier.fillMaxWidth().padding(vertical = 9.dp)) {
                                    Text(person.name, color = Navy, fontWeight = FontWeight.SemiBold)
                                    Text(person.phone, color = Muted, fontSize = 12.sp)
                                    Text("Ближайшая дата: " + next.format(DateTimeFormatter.ofPattern("d MMMM yyyy", Locale("ru"))), color = Blue, fontSize = 13.sp)
                                }
                                HorizontalDivider(color = Pale)
                            }
                        }
                    }
                }
                Text("Сопоставление выполняется по международному номеру телефона. Существующие даты рождения не перезаписываются. Скрытые в Telegram данные получить нельзя.", color = Muted, fontSize = 10.sp, modifier = Modifier.padding(top = 12.dp))
            }
        }
    }
}

private fun nextBirthdayDate(birthday: LocalDate): LocalDate {
    val today = LocalDate.now()
    var next = LocalDate.of(today.year, birthday.monthValue, birthday.dayOfMonth)
    if (next.isBefore(today)) next = next.plusYears(1)
    return next
}
