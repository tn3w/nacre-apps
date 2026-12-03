package org.nacre.authenticator

import android.text.InputType
import android.view.View
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class AutofillTest {
    private val text = InputType.TYPE_CLASS_TEXT
    private val password = text or InputType.TYPE_TEXT_VARIATION_PASSWORD

    @Test
    fun prefersAutofillHints() {
        fun hinted(hint: String, type: Int = text) =
            classify(listOf(hint), type, emptyList())
        assertEquals(FieldKind.Username, hinted("username", password))
        assertEquals(FieldKind.NewPassword, hinted("new-password"))
        assertEquals(FieldKind.Otp, hinted("one-time-code"))
        assertEquals(FieldKind.Password, hinted("current-password"))
    }

    @Test
    fun fallsBackToInputTypeThenWords() {
        assertEquals(FieldKind.Password, classify(emptyList(), password, listOf("f1")))
        val email = text or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
        assertEquals(FieldKind.Username, classify(emptyList(), email, emptyList()))
        assertEquals(FieldKind.Otp, classify(emptyList(), text, listOf("totp_input")))
        assertEquals(FieldKind.Username, classify(emptyList(), text, listOf("login")))
        assertNull(classify(emptyList(), text, listOf("search")))
    }

    @Test
    fun guessesUsernameBeforePassword() {
        val fields = completeForm(
            listOf(
                FormField(1, null),
                FormField(2, null),
                FormField(3, FieldKind.Password),
                FormField(4, null)
            )
        )
        val expected = listOf(null, FieldKind.Username, FieldKind.Password, null)
        assertEquals(expected, fields.map { it.kind })
    }

    @Test
    fun extractsHosts() {
        assertEquals("example.com", hostOf("https://www.example.com/login"))
        assertEquals("example.com", hostOf("example.com/login"))
        assertNull(hostOf("androidapp://com.example"))
        assertNull(hostOf(""))
    }

    @Test
    fun matchesTargetsByExactHostOrAppUrl() {
        val web = Entry(url = "https://www.example.com/login", username = "a")
        val app = Entry(url = "androidapp://com.example.app", username = "a")
        val titled = Entry(title = "com.example.app", url = "https://example.com")
        val chrome = "com.android.chrome"
        assertTrue(Target(chrome, "example.com").matches(web))
        assertFalse(Target(chrome, "login.example.com").matches(web))
        assertFalse(Target(chrome, "evil-example.com").matches(web))
        assertFalse(Target(chrome, "example.com").matches(app))
        assertTrue(Target("com.example.app", null).matches(app))
        assertFalse(Target("com.example.app", null).matches(web))
        assertFalse(Target("com.example.app", null).matches(titled))
        assertFalse(Target("com.evil", null).matches(app))
    }

    @Test
    fun savesOrUpdatesLogins() {
        val target = Target("com.android.chrome", "example.com")
        val saved = Vault().withLogin(target, "alice", "one")
        assertEquals("https://example.com", saved.entries.single().url)

        val updated = saved.withLogin(target, "alice", "two")
        assertEquals("two", updated.entries.single().password)
        assertEquals(2, updated.withLogin(target, "bob", "three").entries.size)

        val subdomain = Target("com.android.chrome", "a.example.com")
        val sub = updated.withLogin(subdomain, "alice", "x")
        assertEquals(listOf("two", "x"), sub.entries.map { it.password })
    }

    @Test
    fun strongPasswordNeverOverwrites() {
        val target = Target("com.android.chrome", "example.com")
        val saved = Vault().withLogin(target, "alice", "old")
        val generated = saved.withLogin(target, "alice", "new", update = false)
        assertEquals(listOf("old", "new"), generated.entries.map { it.password })
    }

    @Test
    fun trustsOnlyAllowlistedBrowserCertificates() {
        val json = """{"apps":[{"type":"android","info":{
            "package_name":"org.mozilla.fennec_fdroid","signatures":[{
            "build":"release","cert_fingerprint_sha256":"06:66:AB"}]}}]}"""
        val allowlist = parseAllowlist(json)
        val fennec = "org.mozilla.fennec_fdroid"
        assertTrue(isTrustedBrowser(allowlist, fennec, setOf("0666AB")))
        assertFalse(isTrustedBrowser(allowlist, fennec, setOf("0666AC")))
        assertFalse(isTrustedBrowser(allowlist, "com.evil", setOf("0666AB")))
        assertFalse(isTrustedBrowser(allowlist, fennec, setOf("0666AB", "0666AC")))
    }

    @Test
    fun skipsHiddenFields() {
        val visible = View.VISIBLE
        val auto = View.IMPORTANT_FOR_AUTOFILL_AUTO
        assertTrue(fillable(visible, 10, 10, auto))
        assertFalse(fillable(View.INVISIBLE, 10, 10, auto))
        assertFalse(fillable(visible, 0, 10, auto))
        assertFalse(fillable(visible, 10, 0, auto))
        assertFalse(fillable(visible, 10, 10, View.IMPORTANT_FOR_AUTOFILL_NO))
    }

    @Test
    fun refusesFormsSpanningDomains() {
        val same = listOf(
            FormField(1, FieldKind.Username, domain = "www.Example.com"),
            FormField(2, FieldKind.Password, domain = "www.Example.com"),
            FormField(3, null, domain = "ads.net")
        )
        assertEquals("example.com", formDomain(same))
        val mixed = same + FormField(4, FieldKind.Password, domain = "evil.net")
        assertThrows(MixedDomainsException::class.java) { formDomain(mixed) }
    }
}
