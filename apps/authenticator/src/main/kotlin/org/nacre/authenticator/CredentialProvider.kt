package org.nacre.authenticator

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.CancellationSignal
import android.os.OutcomeReceiver
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.credentials.CreatePasswordRequest
import androidx.credentials.CreatePasswordResponse
import androidx.credentials.CreatePublicKeyCredentialRequest
import androidx.credentials.CreatePublicKeyCredentialResponse
import androidx.credentials.GetCredentialResponse
import androidx.credentials.GetPasswordOption
import androidx.credentials.GetPublicKeyCredentialOption
import androidx.credentials.PasswordCredential
import androidx.credentials.PublicKeyCredential
import androidx.credentials.exceptions.ClearCredentialException
import androidx.credentials.exceptions.CreateCredentialException
import androidx.credentials.exceptions.CreateCredentialUnknownException
import androidx.credentials.exceptions.GetCredentialException
import androidx.credentials.exceptions.GetCredentialUnknownException
import androidx.credentials.exceptions.domerrors.InvalidStateError
import androidx.credentials.exceptions.publickeycredential.CreatePublicKeyCredentialDomException
import androidx.credentials.provider.AuthenticationAction
import androidx.credentials.provider.BeginCreateCredentialRequest
import androidx.credentials.provider.BeginCreateCredentialResponse
import androidx.credentials.provider.BeginCreatePasswordCredentialRequest
import androidx.credentials.provider.BeginCreatePublicKeyCredentialRequest
import androidx.credentials.provider.BeginGetCredentialOption
import androidx.credentials.provider.BeginGetCredentialRequest
import androidx.credentials.provider.BeginGetCredentialResponse
import androidx.credentials.provider.BeginGetPasswordOption
import androidx.credentials.provider.BeginGetPublicKeyCredentialOption
import androidx.credentials.provider.CallingAppInfo
import androidx.credentials.provider.CreateEntry
import androidx.credentials.provider.CredentialEntry
import androidx.credentials.provider.CredentialProviderService
import androidx.credentials.provider.PasswordCredentialEntry
import androidx.credentials.provider.PendingIntentHandler
import androidx.credentials.provider.ProviderClearCredentialStateRequest
import androidx.credentials.provider.PublicKeyCredentialEntry

enum class CredentialAction { Unlock, Get, Create }

private const val ACTION = "action"
private const val ENTRY = "entry"

private fun credentialIntent(
    context: Context,
    action: CredentialAction,
    entry: String = ""
): PendingIntent =
    PendingIntent.getActivity(
        context,
        nextRequestCode(),
        Intent(context, CredentialActivity::class.java)
            .setData(Uri.fromParts("credential", "$action/$entry", null))
            .putExtra(ACTION, action.name)
            .putExtra(ENTRY, entry),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
    )

private typealias CreateCallback =
    OutcomeReceiver<BeginCreateCredentialResponse, CreateCredentialException>

class PasskeyProviderService : CredentialProviderService() {
    override fun onBeginGetCredentialRequest(
        request: BeginGetCredentialRequest,
        cancellationSignal: CancellationSignal,
        callback: OutcomeReceiver<BeginGetCredentialResponse, GetCredentialException>
    ) {
        val unlock = credentialIntent(this, CredentialAction.Unlock)
        val action = AuthenticationAction("Unlock Authenticator", unlock)
        val response = BeginGetCredentialResponse(authenticationActions = listOf(action))
        callback.onResult(response)
    }

    override fun onBeginCreateCredentialRequest(
        request: BeginCreateCredentialRequest,
        cancellationSignal: CancellationSignal,
        callback: CreateCallback
    ) {
        val supported = request is BeginCreatePublicKeyCredentialRequest ||
            request is BeginCreatePasswordCredentialRequest
        if (!supported) return callback.onError(CreateCredentialUnknownException())
        val create = credentialIntent(this, CredentialAction.Create)
        val entry = CreateEntry.Builder("Authenticator", create).build()
        callback.onResult(BeginCreateCredentialResponse(createEntries = listOf(entry)))
    }

    override fun onClearCredentialStateRequest(
        request: ProviderClearCredentialStateRequest,
        cancellationSignal: CancellationSignal,
        callback: OutcomeReceiver<Void?, ClearCredentialException>
    ) = callback.onResult(null)
}

data class Caller(val packageName: String, val origin: String, val privileged: Boolean) {
    val target get() = Target(packageName, hostOf(origin).takeIf { privileged })
}

class CredentialActivity : ComponentActivity() {
    private val action by lazy {
        CredentialAction.entries.find { it.name == intent.getStringExtra(ACTION) }
    }
    private val result = Intent()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        if (savedInstanceState != null) return finish()
        unlockVault { error ->
            if (error != null) return@unlockVault fail(error)
            runCatching { proceed() }.onFailure(::fail)
        }
    }

    override fun onStop() {
        super.onStop()
        if (!isChangingConfigurations) Store.lock()
    }

    override fun onDestroy() {
        super.onDestroy()
        Store.lock()
    }

    private fun proceed() {
        val entries = Store.vault.value?.entries ?: return finish()
        when (action) {
            CredentialAction.Unlock -> list(entries)
            CredentialAction.Get -> get(entries)
            CredentialAction.Create -> create(entries)
            null -> finish()
        }
    }

    private fun list(entries: List<Entry>) {
        val request = PendingIntentHandler.retrieveBeginGetCredentialRequest(intent)
            ?: return finish()
        val caller = caller(requireNotNull(request.callingAppInfo))
        val credentials = request.beginGetCredentialOptions.flatMap {
            credentialEntries(it, entries, caller)
        }
        val response = BeginGetCredentialResponse(credentialEntries = credentials)
        PendingIntentHandler.setBeginGetCredentialResponse(result, response)
        done()
    }

    private fun credentialEntries(
        option: BeginGetCredentialOption,
        entries: List<Entry>,
        caller: Caller
    ): List<CredentialEntry> = when (option) {
        is BeginGetPublicKeyCredentialOption -> {
            val passkeys = entries.mapNotNull { it.passkey }
            val allowed = WebAuthn.candidates(passkeys, option.requestJson, caller.origin)
            entries.filter { it.passkey in allowed }.map { entry ->
                val intent = credentialIntent(this, CredentialAction.Get, entry.id)
                val passkey = entry.passkey!!
                PublicKeyCredentialEntry.Builder(this, passkey.username, intent, option)
                    .setDisplayName(passkey.rpId)
                    .build()
            }
        }
        is BeginGetPasswordOption -> {
            passwords(entries, caller.target).map { entry ->
                val intent = credentialIntent(this, CredentialAction.Get, entry.id)
                PasswordCredentialEntry.Builder(this, entry.username, intent, option)
                    .setDisplayName(entry.label)
                    .build()
            }
        }
        else -> emptyList()
    }

    private fun get(entries: List<Entry>) {
        val request = PendingIntentHandler.retrieveProviderGetCredentialRequest(intent)
            ?: return finish()
        val entry = entries.first { it.id == intent.getStringExtra(ENTRY) }
        val caller = caller(request.callingAppInfo)
        val credential = request.credentialOptions.firstNotNullOf { option ->
            when (option) {
                is GetPublicKeyCredentialOption -> entry.passkey?.let {
                    val hash = option.clientDataHash.takeIf { caller.privileged }
                    val request = option.requestJson
                    PublicKeyCredential(WebAuthn.assert(it, request, caller.origin, hash))
                }
                is GetPasswordOption -> passwords(listOf(entry), caller.target)
                    .firstOrNull()
                    ?.let { PasswordCredential(it.username, it.password) }
                else -> null
            }
        }
        val response = GetCredentialResponse(credential)
        PendingIntentHandler.setGetCredentialResponse(result, response)
        done()
    }

    private fun create(entries: List<Entry>) {
        val request = PendingIntentHandler.retrieveProviderCreateCredentialRequest(intent)
            ?: return finish()
        val caller = caller(request.callingAppInfo)
        when (val call = request.callingRequest) {
            is CreatePublicKeyCredentialRequest -> {
                val existing = entries.mapNotNull { it.passkey }
                val (passkey, json) =
                    WebAuthn.register(call.requestJson, caller.origin, existing)
                Store.put(passkeyEntry(caller.packageName, passkey))
                val response = CreatePublicKeyCredentialResponse(json)
                PendingIntentHandler.setCreateCredentialResponse(result, response)
            }
            is CreatePasswordRequest -> {
                Store.saveLogin(caller.target, call.id, call.password)
                val response = CreatePasswordResponse()
                PendingIntentHandler.setCreateCredentialResponse(result, response)
            }
            else -> throw IllegalArgumentException()
        }
        done()
    }

    private fun caller(app: CallingAppInfo): Caller {
        require(!app.signingInfo.hasMultipleSigners())
        if (app.isOriginPopulated()) {
            require(isTrustedBrowser(this, app.packageName))
            val origin = requireNotNull(app.getOrigin(allowlistJson(this))).trimEnd('/')
            return Caller(app.packageName, origin, privileged = true)
        }
        val certificate = app.signingInfo.apkContentsSigners.single().toByteArray()
        val origin = APK_KEY_HASH + base64Url(sha256(certificate))
        return Caller(app.packageName, origin, privileged = false)
    }

    private fun passwords(entries: List<Entry>, target: Target) =
        entries.filter { it.password.isNotEmpty() && target.matches(it) }

    private fun fail(error: Any) {
        val message = error as? String ?: "The request could not be completed."
        when (action) {
            CredentialAction.Create -> PendingIntentHandler.setCreateCredentialException(
                result,
                if (error is ExcludedCredentialException) {
                    CreatePublicKeyCredentialDomException(InvalidStateError(), message)
                } else {
                    CreateCredentialUnknownException(message)
                }
            )
            CredentialAction.Get -> PendingIntentHandler.setGetCredentialException(
                result,
                GetCredentialUnknownException(message)
            )
            else -> return finish()
        }
        done()
    }

    private fun done() {
        setResult(RESULT_OK, result)
        Store.lock()
        finish()
    }
}

fun passkeyEntry(packageName: String, passkey: Passkey) = Entry(
    title = if (passkey.app) "$packageName · ${passkey.rpId}" else passkey.rpId,
    username = passkey.username,
    url = if (passkey.app) APP_SCHEME + packageName else "https://${passkey.rpId}",
    passkey = passkey
)
