package org.nacre.authenticator

import android.app.PendingIntent
import android.app.assist.AssistStructure
import android.app.assist.AssistStructure.ViewNode
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.PackageManager.PackageInfoFlags
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import android.os.Parcelable
import android.service.autofill.AutofillService
import android.service.autofill.Dataset
import android.service.autofill.Field
import android.service.autofill.FillCallback
import android.service.autofill.FillRequest
import android.service.autofill.FillResponse
import android.service.autofill.Presentations
import android.service.autofill.SaveCallback
import android.service.autofill.SaveInfo
import android.service.autofill.SaveRequest
import android.text.InputType
import android.view.View
import android.view.WindowManager
import android.view.autofill.AutofillId
import android.view.autofill.AutofillManager
import android.view.autofill.AutofillValue
import android.widget.RemoteViews
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import java.net.URI
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONObject
import org.nacre.core.NacreTheme

enum class FieldKind { Username, Password, NewPassword, Otp }

data class FormField<T>(
    val id: T,
    val kind: FieldKind?,
    val value: String? = null,
    val domain: String? = null
)

data class Target(val packageName: String, val domain: String?) {
    val label get() = domain ?: packageName
    val url get() = domain?.let { "https://$it" } ?: "$APP_SCHEME$packageName"

    fun matches(entry: Entry) =
        if (domain == null) entry.url == url else hostOf(entry.url) == domain
}

const val APP_SCHEME = "androidapp://"

class MixedDomainsException : Exception("Credential fields belong to different domains")

private val requestCodes = AtomicInteger()

fun nextRequestCode() = requestCodes.incrementAndGet()

fun parseAllowlist(json: String): Map<String, Set<String>> {
    val apps = JSONObject(json).getJSONArray("apps")
    return List(apps.length()) { apps.getJSONObject(it).getJSONObject("info") }
        .associate { info ->
            val signatures = info.getJSONArray("signatures")
            val fingerprints = List(signatures.length()) {
                val signature = signatures.getJSONObject(it)
                fingerprint(signature.getString("cert_fingerprint_sha256"))
            }
            info.getString("package_name") to fingerprints.toSet()
        }
}

fun fingerprint(text: String) = text.replace(":", "").uppercase()

fun isTrustedBrowser(
    allowlist: Map<String, Set<String>>,
    packageName: String,
    signers: Set<String>
) = signers.size == 1 && signers.single() in allowlist[packageName].orEmpty()

fun allowlistJson(context: Context) =
    context.resources.openRawResource(R.raw.privileged_browsers)
        .use { it.readBytes().decodeToString() }

fun isTrustedBrowser(context: Context, packageName: String): Boolean {
    val flags = PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong())
    val signing = runCatching {
        context.packageManager.getPackageInfo(packageName, flags).signingInfo
    }.getOrNull() ?: return false
    if (signing.hasMultipleSigners()) return false
    val signers = signing.apkContentsSigners
        .map { fingerprint(sha256(it.toByteArray()).toHexString()) }
        .toSet()
    return isTrustedBrowser(parseAllowlist(allowlistJson(context)), packageName, signers)
}

fun fillable(visibility: Int, width: Int, height: Int, important: Int) =
    visibility == View.VISIBLE && width > 0 && height > 0 &&
        important != View.IMPORTANT_FOR_AUTOFILL_NO &&
        important != View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS

fun <T> formDomain(fields: List<FormField<T>>): String? {
    val domains = fields.filter { it.kind != null }.map { it.domain }.toSet()
    if (domains.size > 1) throw MixedDomainsException()
    return domains.singleOrNull()?.lowercase()?.removePrefix("www.")
}

fun hostOf(url: String): String? {
    if (url.isBlank() || url.startsWith(APP_SCHEME)) return null
    val full = if ("://" in url) url else "https://$url"
    val host = runCatching { URI(full).host }.getOrNull() ?: return null
    return host.lowercase().removePrefix("www.")
}

fun classify(hints: List<String>, inputType: Int, words: List<String>): FieldKind? =
    fromWords(hints) ?: fromInputType(inputType) ?: fromWords(words)

private fun fromWords(words: List<String>): FieldKind? {
    val text = words.joinToString(" ").lowercase().filterNot { it in "-_ " }
    return when {
        listOf("otp", "onetime", "2fa", "totp", "verification").any(text::contains) ->
            FieldKind.Otp
        "newpassword" in text -> FieldKind.NewPassword
        "pass" in text -> FieldKind.Password
        listOf("user", "email", "login", "account").any(text::contains) ->
            FieldKind.Username
        else -> null
    }
}

private fun fromInputType(inputType: Int): FieldKind? {
    val type = inputType and InputType.TYPE_MASK_CLASS
    val variation = inputType and InputType.TYPE_MASK_VARIATION
    val text = type == InputType.TYPE_CLASS_TEXT
    val passwords = listOf(
        InputType.TYPE_TEXT_VARIATION_PASSWORD,
        InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD,
        InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
    )
    val emails = listOf(
        InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS,
        InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS
    )
    val pin = type == InputType.TYPE_CLASS_NUMBER &&
        variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD
    return when {
        text && variation in passwords || pin -> FieldKind.Password
        text && variation in emails -> FieldKind.Username
        else -> null
    }
}

fun <T> completeForm(fields: List<FormField<T>>): List<FormField<T>> {
    if (fields.any { it.kind == FieldKind.Username }) return fields
    val password = fields.indexOfFirst {
        it.kind == FieldKind.Password || it.kind == FieldKind.NewPassword
    }
    val candidate = fields.take(password.coerceAtLeast(0)).lastOrNull { it.kind == null }
        ?: return fields
    return fields.map { if (it === candidate) it.copy(kind = FieldKind.Username) else it }
}

fun Vault.withLogin(
    target: Target,
    username: String,
    password: String,
    update: Boolean = true
): Vault {
    val existing = entries.firstOrNull { target.matches(it) && it.username == username }
    if (existing != null && update) {
        val updated = existing.copy(password = password)
        return copy(entries = entries.map { if (it.id == existing.id) updated else it })
    }
    val entry = Entry(
        title = target.label,
        username = username,
        password = password,
        url = target.url
    )
    return copy(entries = entries + entry)
}

data class Form(val target: Target, val fields: List<FormField<AutofillId>>) {
    fun ids(vararg kinds: FieldKind) = fields.filter { it.kind in kinds }.map { it.id }

    fun value(vararg kinds: FieldKind) =
        fields.firstOrNull { it.kind in kinds && !it.value.isNullOrEmpty() }?.value
}

fun parseForm(context: Context, structure: AssistStructure): Form? {
    val nodes = buildList {
        repeat(structure.windowNodeCount) {
            addNodes(structure.getWindowNodeAt(it).rootViewNode, null)
        }
    }
    val fields = nodes
        .filter { (node, _) -> isTextField(node) }
        .map { (node, domain) -> field(node, domain) }
    val complete = completeForm(fields)
    val domain = runCatching { formDomain(complete) }.getOrElse { return null }

    val packageName = structure.activityComponent.packageName
    val trusted = domain?.takeIf { isTrustedBrowser(context, packageName) }
    return Form(Target(packageName, trusted), complete)
}

private fun isTextField(node: ViewNode) = node.autofillId != null &&
    node.autofillType == View.AUTOFILL_TYPE_TEXT &&
    fillable(node.visibility, node.width, node.height, node.importantForAutofill)

private fun MutableList<Pair<ViewNode, String?>>.addNodes(
    node: ViewNode,
    parent: String?
) {
    val hidden = node.visibility != View.VISIBLE ||
        node.importantForAutofill == View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
    if (hidden) return
    val domain = node.webDomain ?: parent
    add(node to domain)
    repeat(node.childCount) { addNodes(node.getChildAt(it), domain) }
}

private fun field(node: ViewNode, domain: String?): FormField<AutofillId> {
    val html = node.htmlInfo?.attributes.orEmpty().associate { it.first to it.second }
    val hints = node.autofillHints.orEmpty().toList() +
        listOfNotNull(html["autocomplete"])
    val words = listOfNotNull(node.idEntry, node.hint) +
        listOfNotNull(html["name"], html["id"], html["type"])
    val value = node.autofillValue?.takeIf { it.isText }?.textValue?.toString()
    val kind = classify(hints, node.inputType, words)
    return FormField(node.autofillId!!, kind, value, domain)
}

enum class AutofillMode { Fill, Search, Generate, Save }

private const val MODE = "mode"
private const val STRONG_PASSWORD_LENGTH = 20

private fun presentations(context: Context, label: String): Presentations {
    val view = RemoteViews(context.packageName, android.R.layout.simple_list_item_1)
    view.setTextViewText(android.R.id.text1, label)
    return Presentations.Builder().setMenuPresentation(view).build()
}

private fun authentication(context: Context, mode: AutofillMode) =
    PendingIntent.getActivity(
        context,
        nextRequestCode(),
        Intent(context, AutofillActivity::class.java).putExtra(MODE, mode.name),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
    ).intentSender

private fun saveInfo(form: Form): SaveInfo? {
    val passwords = form.ids(FieldKind.Password, FieldKind.NewPassword)
    if (passwords.isEmpty()) return null
    val type = SaveInfo.SAVE_DATA_TYPE_USERNAME or SaveInfo.SAVE_DATA_TYPE_PASSWORD
    return SaveInfo.Builder(type, passwords.toTypedArray())
        .apply {
            val usernames = form.ids(FieldKind.Username)
            if (usernames.isNotEmpty()) setOptionalIds(usernames.toTypedArray())
        }
        .build()
}

private fun Dataset.Builder.fill(ids: List<AutofillId>, value: String?) = apply {
    if (value.isNullOrEmpty()) return@apply
    val field = Field.Builder().setValue(AutofillValue.forText(value)).build()
    ids.forEach { setField(it, field) }
}

private fun entryDataset(context: Context, form: Form, entry: Entry): Dataset {
    val label = listOf(entry.label, entry.username).filter(String::isNotBlank)
    return Dataset.Builder(presentations(context, label.joinToString(" · ")))
        .fill(form.ids(FieldKind.Username), entry.username)
        .fill(form.ids(FieldKind.Password), entry.password)
        .fill(form.ids(FieldKind.Otp), entry.otp?.code())
        .build()
}

private fun authDataset(context: Context, form: Form, label: String, mode: AutofillMode) =
    Dataset.Builder(presentations(context, label))
        .apply { form.fields.forEach { setField(it.id, null) } }
        .setAuthentication(authentication(context, mode))
        .build()

private val DEVICE_LOCK_PACKAGES =
    setOf("android", "com.android.settings", "com.android.systemui")

class VaultAutofillService : AutofillService() {
    private fun fillsFor(target: String) =
        target != packageName && target !in DEVICE_LOCK_PACKAGES

    override fun onFillRequest(
        request: FillRequest,
        cancellationSignal: CancellationSignal,
        callback: FillCallback
    ) {
        val form = parseForm(this, request.fillContexts.last().structure)
            ?: return callback.onSuccess(null)
        val ids = form.fields.filter { it.kind != null }.map { it.id }
        if (ids.isEmpty() || !fillsFor(form.target.packageName)) {
            return callback.onSuccess(null)
        }

        val response = FillResponse.Builder()
            .setAuthentication(
                ids.toTypedArray(),
                authentication(this, AutofillMode.Fill),
                presentations(this, "Unlock Authenticator")
            )
        saveInfo(form)?.let(response::setSaveInfo)
        callback.onSuccess(response.build())
    }

    override fun onSaveRequest(request: SaveRequest, callback: SaveCallback) {
        val form = parseForm(this, request.fillContexts.last().structure)
            ?: return callback.onSuccess()
        val password = form.value(FieldKind.Password, FieldKind.NewPassword)
        if (password == null || !fillsFor(form.target.packageName)) {
            return callback.onSuccess()
        }
        val username = form.value(FieldKind.Username).orEmpty()
        PendingLogin.hold(Triple(form.target, username, password))
        callback.onSuccess(authentication(this, AutofillMode.Save))
    }
}

private object PendingLogin {
    private const val LIFETIME_MILLIS = 120_000L
    private val timer = Handler(Looper.getMainLooper())
    private var value: Triple<Target, String, String>? = null

    fun hold(login: Triple<Target, String, String>) {
        clear()
        value = login
        timer.postDelayed(::clear, LIFETIME_MILLIS)
    }

    fun take() = value.also { clear() }

    fun clear() {
        value = null
        timer.removeCallbacksAndMessages(null)
    }
}

class AutofillActivity : ComponentActivity() {
    private val mode by lazy {
        AutofillMode.entries.find { it.name == intent.getStringExtra(MODE) }
    }
    private val form by lazy {
        val key = AutofillManager.EXTRA_ASSIST_STRUCTURE
        intent.getParcelableExtra(key, AssistStructure::class.java)
            ?.let { parseForm(this, it) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        if (savedInstanceState != null) return finish()
        unlockVault { error ->
            if (error == null) return@unlockVault proceed()
            Toast.makeText(this, error, Toast.LENGTH_LONG).show()
            finish()
        }
    }

    override fun onStop() {
        super.onStop()
        if (!isChangingConfigurations) Store.lock()
    }

    override fun onDestroy() {
        super.onDestroy()
        if (mode == AutofillMode.Save) PendingLogin.clear()
        Store.lock()
    }

    private fun proceed() {
        val vault = Store.vault.value ?: return finish()
        if (mode == AutofillMode.Save) return save()
        val form = form ?: return finish()
        when (mode) {
            AutofillMode.Fill -> finishWith(fillResponse(form, vault.entries))
            AutofillMode.Generate -> finishWith(generate(form))
            AutofillMode.Search -> setContent {
                NacreTheme {
                    SearchPicker(form.target, vault.entries) {
                        finishWith(entryDataset(this, form, it))
                    }
                }
            }
            else -> finish()
        }
    }

    private fun fillResponse(form: Form, entries: List<Entry>): FillResponse {
        val matches = entries.filter(form.target::matches)
        val response = FillResponse.Builder()
        matches.forEach { response.addDataset(entryDataset(this, form, it)) }

        val newPassword = form.ids(FieldKind.NewPassword).isNotEmpty()
        val unknownLogin = matches.isEmpty() && form.ids(FieldKind.Password).isNotEmpty()
        if (newPassword || unknownLogin) {
            val label = "Use strong password"
            response.addDataset(authDataset(this, form, label, AutofillMode.Generate))
        }
        response.addDataset(authDataset(this, form, "Search vault", AutofillMode.Search))
        saveInfo(form)?.let(response::setSaveInfo)
        return response.build()
    }

    private fun generate(form: Form): Dataset {
        val password = generatePassword(STRONG_PASSWORD_LENGTH, CHARACTER_CLASSES.keys)
        val username = form.value(FieldKind.Username).orEmpty()
        Store.saveLogin(form.target, username, password, replace = false)
        return Dataset.Builder(presentations(this, "Strong password"))
            .fill(form.ids(FieldKind.Password, FieldKind.NewPassword), password)
            .build()
    }

    private fun save() {
        val (target, username, password) = PendingLogin.take() ?: return finish()
        Store.saveLogin(target, username, password)
        Toast.makeText(this, "Saved to Authenticator", Toast.LENGTH_SHORT).show()
        Store.lock()
        finish()
    }

    private fun finishWith(result: Parcelable) {
        val data = Intent().putExtra(AutofillManager.EXTRA_AUTHENTICATION_RESULT, result)
        setResult(RESULT_OK, data)
        Store.lock()
        finish()
    }
}

@Composable
private fun SearchPicker(target: Target, entries: List<Entry>, onPick: (Entry) -> Unit) {
    var query by remember { mutableStateOf("") }
    Page("Choose an entry") {
        Text(
            "Filling into ${target.label}. Only pick an entry that belongs to it.",
            Modifier.padding(16.dp, 0.dp, 16.dp, 8.dp),
            color = MaterialTheme.colorScheme.error
        )
        OutlinedTextField(
            query,
            { query = it },
            Modifier.fillMaxWidth().padding(16.dp, 0.dp),
            label = { Text("Search") },
            singleLine = true
        )
        LazyColumn(Modifier.fillMaxSize()) {
            items(entries.filter { it.matches(query) }, key = { it.id }) { entry ->
                Text(
                    listOf(entry.label, entry.username).filter(String::isNotBlank)
                        .joinToString(" · "),
                    Modifier.fillMaxWidth()
                        .clickable { onPick(entry) }
                        .padding(24.dp, 16.dp),
                    style = MaterialTheme.typography.titleMedium
                )
            }
        }
    }
}
