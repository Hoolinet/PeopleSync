package com.paxios.sync

import android.content.Context
import android.provider.ContactsContract
import android.util.Log
import com.google.i18n.phonenumbers.PhoneNumberUtil
import org.drinkless.tdlib.Client
import org.drinkless.tdlib.TdApi
import java.io.File
import java.time.LocalDate
import java.util.Locale
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.Executors

class TelegramManager(private val context: Context) {
    companion object { private const val TAG = "PeopleSyncTelegram" }
    @Volatile private var client: Client? = null
    private val connectionStarting = AtomicBoolean(false)
    private val tdlibInitExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "PeopleSync-TDLib-Init").apply { isDaemon = true }
    }
    private var apiIdValue = 0
    private var apiHashValue = ""
    private var phoneNumber = ""
    @Volatile private var authStep = "idle"
    private val scanRunning = AtomicBoolean(false)
    private val pauseRequested = AtomicBoolean(false)
    private val pauseReported = AtomicBoolean(false)
    @Volatile private var resumeScanAction: (() -> Unit)? = null

    fun pauseScan() { pauseRequested.set(true) }

    fun resumeScan() {
        if (!canResumeScan()) return
        pauseRequested.set(false)
        pauseReported.set(false)
        resumeScanAction?.invoke()
    }

    fun canResumeScan(): Boolean =
        scanRunning.get() && pauseReported.get() && resumeScanAction != null

    // Called only after onPaused reports that all in-flight Telegram requests drained.
    // This releases the old scan session so a clean full scan can start immediately.
    fun discardPausedScan(): Boolean {
        if (!scanRunning.get() || !pauseReported.get()) return false
        resumeScanAction = null
        pauseRequested.set(false)
        pauseReported.set(false)
        scanRunning.set(false)
        return true
    }

    fun start(phone: String, status: (String) -> Unit) {
        val id = BuildConfig.TELEGRAM_API_ID.toIntOrNull()
        val hash = BuildConfig.TELEGRAM_API_HASH
        if (id == null || hash.length < 20) {
            status("Не настроены ключи приложения Telegram. Обратитесь в поддержку People Sync.")
            return
        }
        if (client != null) {
            status("Клиент Telegram уже запущен.")
            return
        }
        if (!connectionStarting.compareAndSet(false, true)) {
            status("Подключение Telegram уже запускается. Подождите…")
            return
        }
        apiIdValue = id
        apiHashValue = hash
        phoneNumber = phone.trim()
        authStep = "starting"
        status("Подготавливаем защищённое соединение с Telegram…")
        // TDLib performs native initialization and database setup. Never run
        // Client.create() on Android's main/UI thread.
        tdlibInitExecutor.execute {
            try {
                File(context.filesDir, "tdlib/files").mkdirs()
                // Client.create may emit the first authorization update before it returns.
                // Queue those updates until the Client reference is published; otherwise
                // handleAuthorization can try to send SetTdlibParameters through a null client.
                val callbackLock = Any()
                var clientReady = false
                val pendingAuthorizationStates = mutableListOf<TdApi.AuthorizationState>()
                val createdClient = Client.create(Client.ResultHandler { update ->
                    if (update is TdApi.UpdateAuthorizationState) {
                        val state = update.authorizationState
                        val dispatchNow = synchronized(callbackLock) {
                            if (clientReady) true else {
                                pendingAuthorizationStates.add(state)
                                false
                            }
                        }
                        if (dispatchNow) handleAuthorization(state, status)
                    }
                }, Client.ExceptionHandler { error ->
                    Log.e(TAG, "TDLib update error", error)
                    status("Ошибка Telegram: " + (error.message ?: "неизвестная ошибка"))
                }, Client.ExceptionHandler { error ->
                    Log.e(TAG, "TDLib callback error", error)
                    status("Ошибка Telegram: " + (error.message ?: "неизвестная ошибка"))
                })
                client = createdClient
                val queuedStates = synchronized(callbackLock) {
                    clientReady = true
                    pendingAuthorizationStates.toList().also { pendingAuthorizationStates.clear() }
                }
                queuedStates.forEach { state -> handleAuthorization(state, status) }
                status("Запускаем защищённое соединение с Telegram…")
            } catch (error: Throwable) {
                Log.e(TAG, "TDLib start failed", error)
                client = null
                authStep = "idle"
                status("Не удалось запустить TDLib: " + (error.message ?: error.javaClass.simpleName))
            } finally {
                connectionStarting.set(false)
            }
        }
    }

    private fun handleAuthorization(state: TdApi.AuthorizationState, status: (String) -> Unit) {
        when (state) {
            is TdApi.AuthorizationStateWaitTdlibParameters -> {
                authStep = "parameters"
                val request = TdApi.SetTdlibParameters().apply {
                    useTestDc = false
                    databaseDirectory = File(context.filesDir, "tdlib").absolutePath
                    filesDirectory = File(context.filesDir, "tdlib/files").absolutePath
                    databaseEncryptionKey = TelegramCredentialsStore.getOrCreateDatabaseKey(context)
                    useFileDatabase = true
                    useChatInfoDatabase = true
                    useMessageDatabase = true
                    useSecretChats = false
                    apiId = apiIdValue
                    apiHash = apiHashValue
                    systemLanguageCode = Locale.getDefault().toLanguageTag().ifBlank { "ru" }
                    deviceModel = android.os.Build.MODEL ?: "Android"
                    systemVersion = android.os.Build.VERSION.RELEASE ?: ""
                    applicationVersion = "1.0.0"
                }
                client?.send(request) { result ->
                    if (result is TdApi.Error) status("Ошибка параметров Telegram: " + result.message)
                }
                status("Инициализация Telegram…")
            }
            is TdApi.AuthorizationStateWaitPhoneNumber -> {
                if (phoneNumber.isBlank()) {
                    authStep = "phone"
                    status("Введите номер Telegram в международном формате.")
                } else {
                    authStep = "phone"
                    client?.send(TdApi.SetAuthenticationPhoneNumber(phoneNumber, null)) { result ->
                        if (result is TdApi.Error) {
                            val raw = result.message
                            val retrySeconds = Regex("retry after\\s+(\\d+)", RegexOption.IGNORE_CASE)
                                .find(raw)?.groupValues?.getOrNull(1)?.toLongOrNull()
                            val message = if (retrySeconds != null) {
                                val hours = retrySeconds / 3600
                                val minutes = (retrySeconds % 3600) / 60
                                val seconds = retrySeconds % 60
                                val wait = buildString {
                                    if (hours > 0) append("$hours ч ")
                                    if (minutes > 0 || hours > 0) append("$minutes мин")
                                    else append("$seconds сек")
                                }.trim()
                                "Telegram временно ограничил отправку кодов. Повторите запрос примерно через $wait. Отмена подключения не снимает ограничение Telegram."
                            } else {
                                "Не удалось отправить код Telegram: $raw"
                            }
                            status(message)
                        }
                    }
                    status("Запрашиваем код подтверждения…")
                }
            }
            is TdApi.AuthorizationStateWaitCode -> { authStep = "code"; status("Введите код из Telegram или SMS.") }
            is TdApi.AuthorizationStateWaitPassword -> { authStep = "password"; status("Введите пароль двухэтапной проверки Telegram.") }
            is TdApi.AuthorizationStateWaitEmailAddress -> { authStep = "email"; status("Telegram запросил адрес электронной почты.") }
            is TdApi.AuthorizationStateWaitEmailCode -> { authStep = "email_code"; status("Введите код из электронной почты.") }
            is TdApi.AuthorizationStateReady -> { authStep = "ready"; status("Telegram подключён. Можно искать совпадения.") }
            is TdApi.AuthorizationStateWaitOtherDeviceConfirmation -> { authStep = "qr"; status("Подтвердите вход на другом устройстве Telegram: " + state.link) }
            is TdApi.AuthorizationStateWaitRegistration -> { authStep = "registration"; status("Номер не зарегистрирован в Telegram. Регистрация здесь не поддерживается.") }
            is TdApi.AuthorizationStateLoggingOut, is TdApi.AuthorizationStateClosing -> status("Завершение сеанса Telegram…")
            is TdApi.AuthorizationStateClosed -> { client = null; authStep = "idle"; status("Сеанс Telegram закрыт.") }
            else -> status("Состояние Telegram: " + state.javaClass.simpleName)
        }
    }

    fun submitAuthInput(value: String, status: (String) -> Unit) {
        val input = value.trim()
        if (input.isBlank()) { status("Введите значение для продолжения."); return }
        val submittedStep = authStep
        val request: TdApi.Function<*> = when (submittedStep) {
            "phone" -> TdApi.SetAuthenticationPhoneNumber(input, null)
            "code" -> TdApi.CheckAuthenticationCode(input)
            "password" -> TdApi.CheckAuthenticationPassword(input)
            "email" -> TdApi.SetAuthenticationEmailAddress(input)
            "email_code" -> TdApi.CheckAuthenticationEmailCode(TdApi.EmailAddressAuthenticationCode(input))
            else -> { status("Сейчас ввод не требуется."); return }
        }
        // Keep the current "enter code/password" prompt while TDLib processes the request.
        // Replacing it with a generic progress message would hide the input field too early.
        val activeClient = client
        if (activeClient == null) {
            status("Соединение с Telegram потеряно. Нажмите «Подключить Telegram» и повторите попытку.")
            return
        }
        activeClient.send(request) { result ->
            if (result is TdApi.Error) {
                val message = when (submittedStep) {
                    "code" -> when {
                        result.message.contains("PHONE_CODE_EXPIRED", true) ->
                            "Срок действия кода Telegram истёк. Запросите новый код и введите его повторно."
                        else ->
                            "Неверный код подтверждения Telegram. Проверьте код и введите его повторно."
                    }
                    "password" ->
                        "Неверный облачный пароль Telegram. Проверьте пароль и введите его повторно."
                    "phone" ->
                        "Telegram не принял номер телефона: ${result.message}. Проверьте номер и попробуйте снова."
                    "email_code" ->
                        "Неверный код из электронной почты Telegram. Проверьте код и введите его повторно."
                    else -> "Telegram: ${result.message}"
                }
                status(message)
            }
        }
    }

    fun currentAuthStep(): String = authStep

    fun isAuthorized(): Boolean = authStep == "ready"

    fun scanPhonebook(
        onResult: (List<Birthday>, String) -> Unit,
        onProgress: (Int, String) -> Unit = { _, _ -> },
        onPaused: (List<Birthday>, String) -> Unit = { _, _ -> }
    ) {
        pauseRequested.set(false)
        pauseReported.set(false)
        resumeScanAction = null
        val active = client
        if (authStep != "ready" || active == null) { onResult(emptyList(), "Сначала подключите Telegram."); return }
        if (!scanRunning.compareAndSet(false, true)) { onResult(emptyList(), "Сканирование уже выполняется."); return }
        Thread({
            try {
                onProgress(2, "Читаем телефонную книгу…")
                // Always scan every current phonebook number. Telegram birthdays can change
                // after a previous scan, so scan history must never suppress a manual rescan.
                val local = readPhoneContacts()
                // Compare the final 10 digits only: 3 operator-code digits + 7 subscriber digits.
                // Formatting, brackets, spaces, hyphens and leading 7/8 are intentionally ignored.
                val byPhone = local.groupBy { phoneMatchKey(it.second) }
                val candidatePhones = local.mapNotNull { phoneMatchKey(it.second).takeIf { key -> key.isNotBlank() } }.toSet()
                if (candidatePhones.isEmpty()) {
                    scanRunning.set(false)
                    onProgress(100, "В телефонной книге нет номеров для проверки.")
                    onResult(emptyList(), "В телефонной книге нет номеров для проверки.")
                    return@Thread
                }
                onProgress(5, "Передаём \${candidatePhones.size} номеров в Telegram для поиска совпадений…")
                // ImportContacts resolves supplied phonebook numbers. GetContacts()
                // only returns users already known to the account and cannot discover new matches.
                val importRows = local
                    .filter { phoneMatchKey(it.second).isNotBlank() }
                    .distinctBy { it.third + ":" + phoneMatchKey(it.second) }
                val importContacts = importRows
                    .map { TdApi.ImportedContact(it.second, it.first, "", TdApi.FormattedText("", emptyArray())) }
                    .toTypedArray()
                active.send(TdApi.ImportContacts(importContacts)) { response ->
                    if (response is TdApi.Error) {
                        scanRunning.set(false)
                        Log.e(TAG, "ImportContacts failed: \${response.code} \${response.message}")
                        onResult(emptyList(), "Telegram не смог проверить номера телефонной книги: " + response.message)
                        return@send
                    }
                    if (response !is TdApi.ImportedContacts) {
                        scanRunning.set(false)
                        onResult(emptyList(), "Telegram вернул неожиданный ответ при проверке номеров.")
                        return@send
                    }
                    val importedByUser = mutableMapOf<Long, MutableList<Triple<String, String, String>>>()
                    response.userIds.forEachIndexed { index, userId ->
                        if (userId != 0L && index < importContacts.size) {
                            importedByUser.getOrPut(userId) { mutableListOf() }.add(importRows[index])
                        }
                    }
                    val localByUser = importedByUser.mapNotNull { (userId, contacts) ->
                        val uniqueContacts = contacts.distinctBy { it.third }
                        if (uniqueContacts.size == 1) userId to uniqueContacts.single() else null
                    }.toMap()
                    val ids = localByUser.keys.toList()
                    val found = mutableListOf<Birthday>()
                    if (ids.isEmpty()) {
                        scanRunning.set(false)
                        onProgress(100, "Telegram не нашёл совпадений по переданным номерам.")
                        onResult(emptyList(), "Проверено номеров телефонной книги: \${candidatePhones.size}. Telegram не вернул совпадений по этим номерам. Даты рождения не найдены.")
                        return@send
                    }
                    onProgress(8, "Telegram сопоставил \${ids.size} пользователей по номерам. Запрашиваем даты рождения…")
                    val lock = Any()
                    val maxInFlight = 3
                    var nextIndex = 0
                    var inFlight = 0
                    var completed = 0
                    var rateLimited = false
                    val hadErrors = AtomicBoolean(false)
                    val finishOnce = AtomicBoolean(false)
                    fun currentFound(): List<Birthday> =
                        synchronized(found) { found.distinctBy { it.phone + ":" + it.date.monthValue + ":" + it.date.dayOfMonth }.sortedBy { it.name.lowercase(Locale.ROOT) } }
                    fun reportPausedIfReady(): Boolean {
                        val ready = synchronized(lock) { pauseRequested.get() && inFlight == 0 }
                        if (ready && pauseReported.compareAndSet(false, true)) {
                            onProgress((8 + (completed.toFloat() / ids.size.toFloat() * 90f).toInt()).coerceIn(8, 98),
                                "Пауза: проверено $completed из \${ids.size}. Можно перенести найденные даты или продолжить.")
                            onPaused(currentFound(), "Сканирование приостановлено. Найдено дат: \${currentFound().size}.")
                        }
                        return ready
                    }
                    fun finishScan() {
                        if (!finishOnce.compareAndSet(false, true)) return
                        resumeScanAction = null
                        scanRunning.set(false)
                        val result = currentFound()
                        if (rateLimited) {
                            onProgress((8 + (completed.toFloat() / ids.size.toFloat() * 90f).toInt()).coerceIn(8, 98), "Пауза: Telegram ограничил частоту запросов.")
                            onResult(result, "Telegram временно ограничил частоту запросов. Проверено $completed из \${ids.size}. Найдено дат: \${result.size}.")
                        } else {
                            if (!hadErrors.get()) saveCheckedPhoneKeys(candidatePhones)
                            onProgress(100, "Сканирование завершено.")
                            val savedMessage = if (hadErrors.get()) "Из-за ошибок Telegram номера не отмечены как полностью проверенные. " else "Проверка номеров завершена. "
                            onResult(result, savedMessage + "Номеров телефонной книги: \${candidatePhones.size}. Совпадений Telegram: \${ids.size}. Найдено доступных дат рождения: \${result.size}.")
                        }
                    }
                    lateinit var scheduleMore: () -> Unit
                    fun completeOne() {
                        var shouldFinish = false
                        var pendingCount = 0
                        synchronized(lock) {
                            inFlight = (inFlight - 1).coerceAtLeast(0)
                            pendingCount = inFlight
                            completed++
                            shouldFinish = (rateLimited && inFlight == 0) || (!rateLimited && completed >= ids.size)
                        }
                        val percent = (8 + (completed.toFloat() / ids.size.toFloat() * 90f).toInt()).coerceIn(8, 98)
                        val progressMessage = if (pauseRequested.get()) {
                            "Завершаем текущие запросы Telegram: осталось $pendingCount…"
                        } else {
                            "Проверено $completed из \${ids.size} пользователей Telegram…"
                        }
                        onProgress(percent, progressMessage)
                        if (shouldFinish) finishScan() else if (!reportPausedIfReady()) scheduleMore()
                    }
                    fun markRateLimit(error: TdApi.Error) {
                        hadErrors.set(true)
                        if (error.code == 429 || error.message.contains("FLOOD_WAIT", true) || error.message.contains("Too Many Requests", true)) {
                            synchronized(lock) { rateLimited = true }
                            onProgress((8 + (completed.toFloat() / ids.size.toFloat() * 90f).toInt()).coerceIn(8, 98), "Telegram попросил снизить частоту запросов…")
                        } else {
                            Log.w(TAG, "Telegram user lookup failed: \${error.code} \${error.message}")
                        }
                    }
                    scheduleMore = {
                        val batch = mutableListOf<Int>()
                        var shouldFinish = false
                        synchronized(lock) {
                            while (!rateLimited && !pauseRequested.get() && inFlight < maxInFlight && nextIndex < ids.size) {
                                batch.add(nextIndex++)
                                inFlight++
                            }
                            shouldFinish = (rateLimited && inFlight == 0) || (!rateLimited && completed >= ids.size)
                        }
                        if (shouldFinish) finishScan()
                        else if (reportPausedIfReady()) { /* retain scan state for resume */ }
                        else batch.forEach { index ->
                            val userId = ids[index]
                            val localContact = localByUser[userId]
                            if (localContact == null) {
                                completeOne()
                            } else {
                                active.send(TdApi.GetUser(userId)) { userResult ->
                                    if (userResult is TdApi.Error) {
                                        markRateLimit(userResult)
                                        completeOne()
                                    } else {
                                        active.send(TdApi.GetUserFullInfo(userId)) { fullResult ->
                                            if (fullResult is TdApi.Error) markRateLimit(fullResult)
                                            else if (fullResult is TdApi.UserFullInfo) {
                                                val date = fullResult.birthdate
                                                if (date != null && date.day in 1..31 && date.month in 1..12) {
                                                    try {
                                                        synchronized(found) {
                                                            found.add(Birthday(localContact.first,
                                                                LocalDate.of(if (date.year > 0) date.year else 2000, date.month, date.day),
                                                                localContact.second, yearKnown = date.year > 0))
                                                        }
                                                    } catch (_: Exception) { }
                                                }
                                            }
                                            completeOne()
                                        }
                                    }
                                }
                            }
                        }
                    }
                    resumeScanAction = { scheduleMore() }
                    scheduleMore()
                }
            } catch (error: Throwable) {
                scanRunning.set(false)
                Log.e(TAG, "Scan failed", error)
                onResult(emptyList(), "Ошибка сканирования: " + (error.message ?: error.javaClass.simpleName))
            }
        }, "PeopleSync-contact-scan").start()
    }

    private fun phoneKey(phone: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(phone.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    fun resetScanHistory() {
        context.getSharedPreferences("people_sync_scan_state", Context.MODE_PRIVATE)
            .edit().remove("checked_phone_hashes").apply()
    }

    private fun loadCheckedPhoneKeys(): Set<String> =
        context.getSharedPreferences("people_sync_scan_state", Context.MODE_PRIVATE)
            .getStringSet("checked_phone_hashes", emptySet())
            ?.toSet() ?: emptySet()

    private fun saveCheckedPhoneKeys(phones: Set<String>) {
        if (phones.isEmpty()) return
        val prefs = context.getSharedPreferences("people_sync_scan_state", Context.MODE_PRIVATE)
        val merged = (prefs.getStringSet("checked_phone_hashes", emptySet()) ?: emptySet()).toMutableSet()
        merged.addAll(phones.map { phoneKey(it) })
        prefs.edit().putStringSet("checked_phone_hashes", merged).apply()
    }

    private fun readPhoneContacts(): List<Triple<String, String, String>> {
        val region = Locale.getDefault().country.ifBlank { "RU" }
        val result = mutableListOf<Triple<String, String, String>>()
        val projection = arrayOf(
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
            ContactsContract.CommonDataKinds.Phone.NUMBER,
            ContactsContract.CommonDataKinds.Phone.CONTACT_ID
        )
        context.contentResolver.query(ContactsContract.CommonDataKinds.Phone.CONTENT_URI, projection, null, null, null)?.use { cursor ->
            val nameCol = cursor.getColumnIndexOrThrow(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME)
            val phoneCol = cursor.getColumnIndexOrThrow(ContactsContract.CommonDataKinds.Phone.NUMBER)
            val rawCol = cursor.getColumnIndexOrThrow(ContactsContract.CommonDataKinds.Phone.CONTACT_ID)
            while (cursor.moveToNext()) {
                val name = cursor.getString(nameCol).orEmpty()
                val phone = normalizePhone(cursor.getString(phoneCol).orEmpty(), region)
                if (phone.isNotBlank()) result.add(Triple(name.ifBlank { "Контакт" }, phone, cursor.getLong(rawCol).toString()))
            }
        }
        return result
    }

    private fun phoneMatchKey(value: String): String {
        // Keep exactly the last 10 digits: operator code (3) + subscriber number (7).
        // This makes +7/8 prefixes and visual formatting irrelevant.
        val digits = value.filter { it.isDigit() }
        return if (digits.length >= 10) digits.takeLast(10) else ""
    }

    private fun normalizePhone(value: String, region: String = Locale.getDefault().country.ifBlank { "RU" }): String {
        val util = PhoneNumberUtil.getInstance()
        // Preserve the complete international number for Telegram contact import.
        // The final-10-digit key is used only for matching after Telegram resolves it.
        val regions = listOf(region, "RU", "KZ", "BY", "UA").distinct()
        for (candidateRegion in regions) {
            try {
                val parsed = util.parse(value.trim(), candidateRegion)
                if (util.isValidNumber(parsed)) {
                    return util.format(parsed, PhoneNumberUtil.PhoneNumberFormat.E164)
                }
            } catch (_: Exception) { }
        }
        val digits = value.filter { it.isDigit() }
        return if (digits.length >= 10) "+$digits" else ""
    }

    fun close() {
        val active = client
        client = null
        authStep = "idle"
        try {
            if (active != null) {
                // Log out first so TDLib removes the authenticated session from its local database.
                active.send(TdApi.LogOut()) {
                    try { active.send(TdApi.Close()) { } } catch (_: Exception) { }
                }
            }
        } catch (_: Exception) {
            try { active?.send(TdApi.Close()) { } } catch (_: Exception) { }
        }
    }
}
