package io.nekohasekai.sagernet.bg

import android.os.Parcelable
import io.nekohasekai.sagernet.outbound.json.JsonArray
import io.nekohasekai.sagernet.outbound.json.JsonInput
import io.nekohasekai.sagernet.outbound.json.JsonObject
import kotlinx.parcelize.Parcelize

/**
 * The sign-in side of the running instance's OpenVPN/OpenConnect/IKEv2/SSTP endpoints that [VpnAuthRuntime] reports to the UI
 * (ISagerNetService.vpnAuthState, cbVpnAuthUpdate): the challenges left to a person (the desktop's VpnAuthChallenge)
 * and the endpoints stopped on an error, each with the name of the profile behind it.
 */
@Parcelize
data class VpnAuthState(
    val challenges: List<Challenge> = emptyList(),
    val failures: List<Failure> = emptyList(),
    /** Tags of the endpoints whose tunnel is up. */
    val connected: Set<String> = emptySet(),
) : Parcelable {

    @Parcelize
    data class Option(val value: String, val label: String) : Parcelable

    @Parcelize
    data class Field(
        val submissionKey: String,
        val name: String,
        val label: String,
        /** text | password | select | hidden */
        val kind: String,
        val value: String,
        val options: List<Option>,
    ) : Parcelable

    @Parcelize
    data class Challenge(
        val tag: String,
        val name: String,
        val id: String,
        /** openvpn: credentials | secret | message | open-url; openconnect: form | browser */
        val kind: String,
        val username: String,
        val message: String,
        val banner: String,
        val error: String,
        val url: String,
        /** False: the answer is a secret and is masked. */
        val echo: Boolean,
        /** Unix seconds, 0 = none. */
        val deadline: Long,
        val fields: List<Field>,
    ) : Parcelable {
        val key: String get() = "$tag\u001f$id"

        fun expired(nowMs: Long = System.currentTimeMillis()): Boolean = deadline > 0 && deadline * 1000 <= nowMs
    }

    /** An endpoint stopped on [error]; [authFailed]: the server refused the sign-in, which only a restart tries again. */
    @Parcelize
    data class Failure(val tag: String, val name: String, val error: String, val authFailed: Boolean) : Parcelable

    fun challenge(tag: String): Challenge? = challenges.firstOrNull { it.tag == tag }

    fun failure(tag: String): Failure? = failures.firstOrNull { it.tag == tag }

    companion object {
        const val KIND_CREDENTIALS = "credentials"
        const val KIND_SECRET = "secret"
        const val KIND_MESSAGE = "message"
        const val KIND_OPEN_URL = "open-url"
        const val KIND_FORM = "form"
        const val KIND_BROWSER = "browser"

        const val FIELD_PASSWORD = "password"
        const val FIELD_SELECT = "select"
        const val FIELD_HIDDEN = "hidden"

        private const val STATE_ERROR = "error"

        @JvmField
        val EMPTY = VpnAuthState()

        /** Instance.vpnStatus's endpoint list; [nameOf] names an endpoint by its tag. */
        fun fromCore(statusJson: String?, nameOf: (String) -> String): VpnAuthState {
            val endpoints = statusJson?.let(JsonInput::parseValue) as? JsonArray ?: return EMPTY
            val challenges = ArrayList<Challenge>()
            val failures = ArrayList<Failure>()
            val connected = LinkedHashSet<String>()
            for (item in endpoints) {
                val endpoint = item as? JsonObject ?: continue
                val tag = endpoint.string("tag")
                if (endpoint.bool("connected")) connected.add(tag)
                if (endpoint.isObject("challenge")) {
                    challengeOf(endpoint.obj("challenge"), nameOf(tag))
                        .takeIf { it.id.isNotEmpty() }
                        ?.let { challenges.add(if (it.tag.isEmpty()) it.copy(tag = tag) else it) }
                } else if (endpoint.string("state") == STATE_ERROR) {
                    failures.add(Failure(tag, nameOf(tag), endpoint.string("error"), endpoint.bool("auth_failed")))
                }
            }
            return VpnAuthState(challenges, failures, connected)
        }

        private fun challengeOf(obj: JsonObject, name: String) = Challenge(
            tag = obj.string("endpoint_tag"),
            name = name,
            id = obj.string("id"),
            kind = obj.string("kind"),
            username = obj.string("username"),
            message = obj.string("message"),
            banner = obj.string("banner"),
            error = obj.string("error"),
            url = obj.string("url"),
            echo = obj.bool("echo"),
            deadline = obj.integer("deadline"),
            fields = obj.array("fields").mapNotNull { item ->
                val field = item as? JsonObject ?: return@mapNotNull null
                Field(
                    submissionKey = field.string("submission_key"),
                    name = field.string("name"),
                    label = field.string("label"),
                    kind = field.string("kind"),
                    value = field.string("value"),
                    options = field.array("options").mapNotNull { option ->
                        (option as? JsonObject)?.let { Option(it.string("value"), it.string("label")) }
                    },
                )
            },
        )
    }
}
