package org.taku.vault

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Host checks for the Vault's own rules: what an app learns from `capabilities`, which origins a
 * fill or generated login accepts, what Autofill suggestions carry, and that an interrupted edit
 * keeps the item readable. The store and matcher are the production sources; only Android
 * (Keystore, the lock screen, the package manager, activities) is replaced.
 */
object VaultStoreHostTest {
    private var passed = 0

    @JvmStatic
    fun main(args: Array<String>) {
        testCapabilitiesCountOnlyTheAppsOwnItems()
        testSettingsRejectUnknownKeysAndGateLoopback()
        testFillsAndGeneratedLoginsRequireHttps()
        testInterruptedEditKeepsSecretsReadable()
        testAutofillIgnoresWebDomainsFromOrdinaryApps()
        testAutofillMatchesSurfOriginsLikeAgentFills()
        testAutofillPackageMatchNeedsRecordedSigner()
        testAutofillSuggestionsCarryNoValues()
        println("ALL $passed TAKU VAULT HOST TESTS PASSED")
    }

    // ---------------------------------------------------------------------------------------
    // Fake Android host
    // ---------------------------------------------------------------------------------------

    /** AES-GCM with the store's AAD, so a version mismatch fails exactly as on the device. */
    private class SoftwareCipher : VaultCipher {
        private val key = SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")
        private val rng = SecureRandom()
        var secure = true

        override fun ensureDeviceUnlocked() {}
        override fun isDeviceSecure(): Boolean = secure
        override fun keystoreBackend(): String = "host"

        override fun encryptSecrets(vaultId: String, kind: String, version: Int, secrets: Map<String, String>): JSONObject {
            val iv = ByteArray(12).also { rng.nextBytes(it) }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
            cipher.updateAAD("$vaultId|$kind|$version".toByteArray(StandardCharsets.UTF_8))
            val plain = JSONObject().apply { secrets.forEach { (k, v) -> put(k, v) } }.toString()
            val ct = cipher.doFinal(plain.toByteArray(StandardCharsets.UTF_8))
            return JSONObject().put("iv", Base64.getEncoder().encodeToString(iv)).put("ct", Base64.getEncoder().encodeToString(ct))
        }

        override fun decryptSecrets(vaultId: String, kind: String, version: Int, envelope: JSONObject): LinkedHashMap<String, String> {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, Base64.getDecoder().decode(envelope.getString("iv"))))
            cipher.updateAAD("$vaultId|$kind|$version".toByteArray(StandardCharsets.UTF_8))
            val obj = JSONObject(String(cipher.doFinal(Base64.getDecoder().decode(envelope.getString("ct"))), StandardCharsets.UTF_8))
            val out = LinkedHashMap<String, String>()
            for (k in obj.keys()) out[k] = obj.getString(k)
            return out
        }
    }

    private class FakeHost(override val filesDir: File) : VaultHost {
        override val cipher = SoftwareCipher()
        val shown = ArrayList<String>()
        val signers = HashMap<String, List<String>>()
        var failWritesTo: String? = null

        override fun autofillEnabled(): Boolean = false
        override fun showConfirmation(confirmationId: String): Boolean = shown.add(confirmationId)
        override fun packageSigners(packageName: String): List<String>? = signers[packageName]
        override fun beforeWrite(target: File) {
            if (target.name == failWritesTo) throw IOException("simulated crash before writing ${target.name}")
        }
    }

    private fun newDir(): File = Files.createTempDirectory("vault-host").toFile()

    private fun check(condition: Boolean, message: String) {
        if (!condition) throw AssertionError("FAIL: $message")
        passed++
    }

    private fun expectCode(code: String, message: String, block: () -> Unit) {
        try {
            block()
        } catch (e: VaultError) {
            check(e.code == code, "$message: expected $code, got ${e.code} (${e.message})")
            return
        }
        throw AssertionError("FAIL: $message: expected $code, nothing was thrown")
    }

    private fun login(
        store: VaultStore,
        label: String,
        password: String,
        origins: List<String> = emptyList(),
        packages: List<String> = emptyList(),
        policy: VaultPolicy = VaultPolicy(VaultPolicyMode.CONFIRM_ALWAYS),
    ): VaultMeta = store.saveItemFromGui(
        existingId = null, kind = VaultKind.LOGIN, label = label, publicFields = mapOf("username" to "ada"),
        secretFields = mapOf("password" to password), origins = origins, packages = packages,
        allowedHttpHosts = emptyList(), policy = policy,
    )

    private fun card(store: VaultStore): VaultMeta = store.saveItemFromGui(
        existingId = null, kind = VaultKind.CARD, label = "Visa",
        publicFields = mapOf("holderName" to "Ada Lovelace", "expMonth" to "4", "expYear" to "2031"),
        secretFields = mapOf("number" to "4242424242424242", "cvv" to "123"),
        origins = emptyList(), packages = emptyList(), allowedHttpHosts = emptyList(),
        policy = VaultPolicy(VaultPolicyMode.CONFIRM_ALWAYS, requireBiometric = true),
    )

    private fun fillTarget(vaultId: String, origin: String) = JSONObject()
        .put("vaultId", vaultId).put("targetType", "web").put("targetKey", "doc-1").put("originOrPkg", origin)
        .put("threadId", "thread-1").put("turnId", "turn-1").put("allocationId", "alloc-1").put("controlRevision", 3)
        .put("fields", JSONArray().put("password"))

    // ---------------------------------------------------------------------------------------
    // Tests
    // ---------------------------------------------------------------------------------------

    private fun testCapabilitiesCountOnlyTheAppsOwnItems() {
        val store = VaultStore(FakeHost(newDir()))
        login(store, "A", "pw-a-1", packages = listOf("com.example.a"))
        login(store, "B", "pw-b-1", packages = listOf("com.example.b"))
        login(store, "B2", "pw-b-2", packages = listOf("com.example.b"))
        card(store)
        check(store.capabilities().getInt("itemCount") == 4, "a trusted caller sees the whole Vault's count")
        check(store.capabilities(setOf("com.example.a")).getInt("itemCount") == 1, "app A counts only its own item")
        check(store.capabilities(setOf("com.example.b")).getInt("itemCount") == 2, "app B counts only its own items")
        check(store.capabilities(setOf("com.example.c")).getInt("itemCount") == 0, "an app with no items counts none")
    }

    private fun testSettingsRejectUnknownKeysAndGateLoopback() {
        val host = FakeHost(newDir())
        val store = VaultStore(host)
        expectCode("INVALID_ARGUMENT", "the removed auto-lock setting is refused, not silently stored") {
            store.requestSettingsUpdate(JSONObject().put("autoLockTimeoutSec", 600), "shell", 2000)
        }
        check(!store.readSettings().toJson().has("autoLockTimeoutSec"), "settings no longer report an auto-lock")
        val pending = store.requestSettingsUpdate(JSONObject().put("allowLoopbackWebFills", true), "shell", 2000)
        check(pending.getString("status") == "pending_user_confirmation", "turning on loopback fills waits for the user")
        check(host.shown.size == 1 && !store.readSettings().allowLoopbackWebFills, "nothing changes before the user answers")
        val off = store.requestSettingsUpdate(JSONObject().put("allowLoopbackWebFills", false), "shell", 2000)
        check(!off.has("status") && !off.getBoolean("allowLoopbackWebFills"), "turning it off applies at once")
    }

    private fun testFillsAndGeneratedLoginsRequireHttps() {
        val store = VaultStore(FakeHost(newDir()))
        val item = login(store, "Local", "pw-local-1")
        expectCode("HTTPS_REQUIRED", "a loopback page is refused by default") {
            store.prepareFill(fillTarget(item.vaultId, "http://127.0.0.1:8080"))
        }
        expectCode("HTTPS_REQUIRED", "plain HTTP elsewhere is refused") {
            store.prepareFill(fillTarget(item.vaultId, "http://shop.example"))
        }
        check(store.prepareFill(fillTarget(item.vaultId, "https://shop.example")).getBoolean("canAlwaysAllow"),
            "an HTTPS page may be always-allowed")

        store.updateSettings(JSONObject().put("allowLoopbackWebFills", true), "gui")
        val prepared = store.prepareFill(fillTarget(item.vaultId, "http://localhost:8080"))
        check(prepared.getString("decision") == "confirm", "with the developer setting a loopback fill still asks")
        check(!prepared.getBoolean("canAlwaysAllow"), "a loopback page is never offered Always allow")
        val granted = store.authorizeFill(
            fillTarget(item.vaultId, "http://localhost:8080").put("approved", true).put("alwaysAllowForOrigin", true), 0,
        )
        check(granted.has("grantNonce"), "the approved loopback fill gets its one grant")
        check(store.getItem(item.vaultId).bindings.approvedOrigins.isEmpty(), "Always allow is ignored for a loopback page")
        expectCode("HTTPS_REQUIRED", "a generated login is never bound to loopback, whatever the setting") {
            store.generateLogin(JSONObject().put("label", "L").put("username", "u").put("origin", "http://localhost:3000"), "shell")
        }
        expectCode("HTTPS_REQUIRED", "a generated login is never bound to plain HTTP") {
            store.generateLogin(JSONObject().put("label", "L").put("username", "u").put("origin", "http://shop.example"), "shell")
        }
    }

    private fun testInterruptedEditKeepsSecretsReadable() {
        val dir = newDir()
        val host = FakeHost(dir)
        val store = VaultStore(host)
        val item = login(store, "Bank", "old-password-1", origins = listOf("https://bank.example"))
        val secrets = File(dir, "vault/secrets")

        host.failWritesTo = "meta.json"
        try {
            store.saveItemFromGui(
                existingId = item.vaultId, kind = VaultKind.LOGIN, label = "Bank", publicFields = mapOf("username" to "ada"),
                secretFields = mapOf("password" to "new-password-2"), origins = listOf("https://bank.example"),
                packages = emptyList(), allowedHttpHosts = emptyList(), policy = item.policy,
            )
            throw AssertionError("FAIL: the edit should have failed at meta.json")
        } catch (_: IOException) {
        }
        host.failWritesTo = null
        check(store.revealSecretsForGui(item.vaultId)["password"] == "old-password-1", "the running store keeps the old item")

        // A fresh process reads what the crash left on disk.
        val restarted = VaultStore(host)
        check(restarted.getItem(item.vaultId).version == 1, "meta.json still names version 1")
        check(restarted.revealSecretsForGui(item.vaultId)["password"] == "old-password-1",
            "the old secrets still decrypt after a crash between the envelope and meta.json")
        check(secrets.list()!!.toSet() == setOf("${item.vaultId}.v1.enc"), "only the version meta.json names is kept")

        val edited = restarted.saveItemFromGui(
            existingId = item.vaultId, kind = VaultKind.LOGIN, label = "Bank", publicFields = mapOf("username" to "ada"),
            secretFields = mapOf("password" to "new-password-2"), origins = listOf("https://bank.example"),
            packages = emptyList(), allowedHttpHosts = emptyList(), policy = item.policy,
        )
        check(edited.version == 2 && restarted.revealSecretsForGui(item.vaultId)["password"] == "new-password-2", "a finished edit reads back")
        check(secrets.list()!!.toSet() == setOf("${item.vaultId}.v2.enc"), "a finished edit removes the replaced envelope")

        // A crash after meta.json was saved but before the old file was removed.
        File(secrets, "${item.vaultId}.v1.enc").writeText("{}")
        VaultStore(host)
        check(secrets.list()!!.toSet() == setOf("${item.vaultId}.v2.enc"), "a stale envelope is removed on the next start")

        restarted.deleteItem(item.vaultId, "gui")
        check(secrets.list()!!.isEmpty(), "deleting an item removes its envelopes")
    }

    private fun browser(domain: String, scheme: String? = "https") =
        VaultAutofillCaller("org.taku.surf", listOf("platform"), trustedBrowser = true, webDomain = domain, webScheme = scheme)

    private fun app(pkg: String, signer: String?, domain: String? = null) =
        VaultAutofillCaller(pkg, signer?.let { listOf(it) }, trustedBrowser = false, webDomain = domain, webScheme = "https")

    private val loginTargets = mapOf<String, Any>("username" to "view-user", "password" to "view-pass")

    private fun testAutofillIgnoresWebDomainsFromOrdinaryApps() {
        val store = VaultStore(FakeHost(newDir()))
        login(store, "Bank", "bank-password-1", origins = listOf("https://bank.example"))
        check(store.offerAutofill(app("com.evil.phish", "evil", domain = "bank.example"), false, loginTargets).isEmpty(),
            "an app that claims a bank's web domain gets no login")
        check(store.offerAutofill(browser("bank.example"), false, loginTargets).size == 1, "Taku Surf on the bank's HTTPS page does")
    }

    private fun testAutofillMatchesSurfOriginsLikeAgentFills() {
        val store = VaultStore(FakeHost(newDir()))
        login(store, "Exact", "exact-password-1", origins = listOf("https://bank.example"))
        login(store, "Wide", "wide-password-1", origins = listOf("https://shop.example"),
            policy = VaultPolicy(VaultPolicyMode.CONFIRM_ALWAYS, allowSubdomains = true))
        login(store, "Cleartext", "http-password-1", origins = listOf("http://plain.example"))
        check(store.offerAutofill(browser("bank.example", scheme = "http"), false, loginTargets).isEmpty(), "an HTTP page gets nothing")
        check(store.offerAutofill(browser("bank.example", scheme = null), false, loginTargets).isEmpty(), "a page with no scheme gets nothing")
        check(store.offerAutofill(browser("login.bank.example"), false, loginTargets).isEmpty(),
            "a subdomain needs allowSubdomains")
        check(store.offerAutofill(browser("evilbank.example"), false, loginTargets).isEmpty(), "a look-alike host does not match")
        check(store.offerAutofill(browser("login.shop.example"), false, loginTargets).size == 1, "allowSubdomains admits a subdomain")
        check(store.offerAutofill(browser("plain.example"), false, loginTargets).isEmpty(), "an HTTP-bound login is never offered")
        check(store.offerAutofill(browser("plain.example", scheme = "http"), false, loginTargets).isEmpty(),
            "not even to the HTTP page it was saved for")
    }

    private fun testAutofillPackageMatchNeedsRecordedSigner() {
        val host = FakeHost(newDir())
        host.signers["com.bank.app"] = listOf("old-key", "bank-key")
        val store = VaultStore(host)
        val item = login(store, "Bank app", "bank-app-password", packages = listOf("com.bank.app", "com.not.installed"))
        check(item.bindings.packageSigners == mapOf("com.bank.app" to "bank-key"), "binding records the current signer of installed apps")
        check(store.offerAutofill(app("com.bank.app", "bank-key"), false, loginTargets).size == 1, "the same app gets the login")
        check(store.offerAutofill(app("com.bank.app", "other-key"), false, loginTargets).isEmpty(),
            "a re-install signed by someone else gets nothing")
        check(store.offerAutofill(app("com.not.installed", "any-key"), false, loginTargets).isEmpty(),
            "a package bound before it was installed gets nothing until it is bound again")
        check(store.offerAutofill(VaultAutofillCaller("org.taku.surf", listOf("platform"), true, null, null), false, loginTargets).isEmpty(),
            "a browser without a trusted page gets no package logins")

        // Keeping a package keeps its recorded signer, even if the installed app changed since.
        host.signers["com.bank.app"] = listOf("attacker-key")
        val edited = store.saveItemFromGui(
            existingId = item.vaultId, kind = VaultKind.LOGIN, label = "Bank app 2", publicFields = mapOf("username" to "ada"),
            secretFields = emptyMap(), origins = emptyList(), packages = listOf("com.bank.app"), allowedHttpHosts = emptyList(),
            policy = item.policy,
        )
        check(edited.bindings.packageSigners["com.bank.app"] == "bank-key", "an edit does not re-trust a replaced app")
        val policyArgs = JSONObject().put("vaultId", item.vaultId).put("bindings", JSONObject()
            .put("packages", JSONArray().put("com.bank.app"))
            .put("packageSigners", JSONObject().put("com.bank.app", "attacker-key")))
        val updated = store.updatePolicy(policyArgs, "gui")
        check(updated.bindings.packageSigners["com.bank.app"] == "bank-key", "a caller cannot supply a signer")
    }

    private fun testAutofillSuggestionsCarryNoValues() {
        val host = FakeHost(newDir())
        val store = VaultStore(host)
        val visa = card(store)
        val cardTargets = mapOf<String, Any>("number" to "view-number", "cvv" to "view-cvv", "exp_mmyy" to "view-exp")
        val offers = store.offerAutofill(app("com.any.shop", "shop-key"), true, cardTargets)
        check(offers.size == 1 && offers[0].vaultId == visa.vaultId, "a card form is offered the card")
        val offer = offers[0]
        check(offer.requireVerification, "a card is always released behind verification")
        check(!offer.toString().contains("4242424242424242") && !offer.toString().contains("123,") &&
            !offer.presentation.contains("123"), "the suggestion carries no card number or CVV")
        check(offer.fields == listOf("number", "cvv", "exp_mmyy"), "the suggestion names the fields it will fill")
        val request = store.autofillRequest(offer.nonce)!!
        check(request.destination == "com.any.shop" && request.requireVerification, "the verification screen shows the app and asks")
        expectCode("VERIFICATION_REQUIRED", "a card is not released without verification") {
            store.completeAutofill(offer.nonce, verified = false)
        }
        expectCode("APPROVAL_EXPIRED", "a refused suggestion is spent") { store.completeAutofill(offer.nonce, verified = true) }

        val again = store.offerAutofill(app("com.any.shop", "shop-key"), true, cardTargets).single()
        val values = store.completeAutofill(again.nonce, verified = true)
        check(values == mapOf("number" to "4242424242424242", "cvv" to "123", "exp_mmyy" to "04/31"), "verified values reach the form")
        expectCode("APPROVAL_EXPIRED", "a suggestion is single-use") { store.completeAutofill(again.nonce, verified = true) }

        val bank = login(store, "Bank", "bank-password-1", origins = listOf("https://bank.example"))
        val loginOffer = store.offerAutofill(browser("bank.example"), false, loginTargets).single()
        check(!loginOffer.requireVerification, "a login without Require Biometric needs only the pick")
        check(store.completeAutofill(loginOffer.nonce, verified = false)["password"] == "bank-password-1", "and then fills")

        val stale = store.offerAutofill(browser("bank.example"), false, loginTargets).single()
        store.updatePolicy(JSONObject().put("vaultId", bank.vaultId).put("bindings", JSONObject()
            .put("origins", JSONArray().put("https://other.example"))), "gui")
        check(store.autofillRequest(stale.nonce) == null, "a suggestion for an item that no longer matches is gone")
        expectCode("STALE_TARGET", "and cannot be released") { store.completeAutofill(stale.nonce, verified = true) }

        val audit = store.listAudit(bank.vaultId, 10).map { it.action to it.outcome }
        check(("autofill" to "approved") in audit, "Autofill releases are audited")
    }
}
