package dev.codex.hfutcampus

import android.content.Context
import org.json.JSONObject

/**
 * Build-time integration boundary for the campus operator's Android SDK.
 * Implementations are reviewed, digest-pinned and compiled into the isolated test APK.
 * This is not a plugin API. Never load code, destinations or credentials from the user.
 */
interface HuiXinDirectSdk {
    /** Local initialization only. The SDK checks app identity and its own provisioning. */
    fun initialize(app: Context)

    /** Local, nonblocking. Null when unenrolled, suspended or expired. Never return key material. */
    fun enrollment(): Enrollment?

    /** Verify the session and independently resolve the exact beneficiary over authenticated TLS. */
    fun resolve(session: String, item: String, target: String): Beneficiary?

    /** One signed form POST to the fixed campus payment route. No automatic retries or redirects. */
    fun pay(session: String, fields: Map<String, String>): JSONObject

    /** Fetch authenticated order evidence from the provider. No deduction or other write here. */
    fun inspect(session: String, order: String): Evidence?

    /** A public, stable operator identifier and the approved HTTPS origin, with no path. */
    class Enrollment(val issuer: String, val origin: String, val packageName: String)

    /** Account is the client's account reference derived independently from the authenticated user. */
    class Beneficiary(val account: String, val item: String, val target: String, val data: JSONObject)

    enum class State { AWAITING_PAYMENT, SETTLED, OTHER }

    /** Never manufacture this from a request, acceptance message or balance delta. */
    class Evidence(
        val order: String, val account: String, val item: String, val target: String,
        val cents: Int, val state: State
    )
}
