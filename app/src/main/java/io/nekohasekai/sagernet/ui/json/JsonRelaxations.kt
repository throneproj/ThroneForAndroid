package io.nekohasekai.sagernet.ui.json

import android.os.Parcelable
import io.nekohasekai.sagernet.ui.json.engine.JsonType
import io.nekohasekai.sagernet.ui.json.engine.SchemaValidator
import kotlinx.parcelize.Parcelize

/** Per-editor schema relaxations (the desktop's AllowExtraType plus what Throne's own stored forms need). */
@Parcelize
data class JsonRelaxations(
    /** Keys Throne writes that the sing-box schema does not know, by instance pointer ("" = root, "/tls"). */
    val extraKeys: List<ExtraKey> = emptyList(),
    /** An extra accepted type for a property name anywhere in the document (desktop AllowExtraType). */
    val extraTypes: List<ExtraType> = emptyList(),
    /** Values Throne stores that the schema's lists lack, by instance pointer. */
    val extraValues: Map<String, String> = emptyMap(),
    /** Throne type names of the root object mapped to the schema's (`openvpn` -> `openvpn-client`). */
    val typeAliases: Map<String, String> = emptyMap(),
    /** Versions of the root object mapped to those the schema has. */
    val versionAliases: Map<Int, Int> = emptyMap(),
    val unknownKeysAsWarnings: Boolean = false,
) : Parcelable {

    /** With [ifUnknown] the schema still checks the key where it has it. */
    @Parcelize
    data class ExtraKey(val pointer: String, val key: String, val ifUnknown: Boolean = false) : Parcelable

    @Parcelize
    data class ExtraType(val key: String, val type: JsonType) : Parcelable

    fun applyTo(validator: SchemaValidator) {
        for (extra in extraKeys) validator.allowExtraKey(extra.pointer, extra.key, extra.ifUnknown)
        for (extra in extraTypes) validator.allowExtraType(extra.key, extra.type)
        for ((pointer, value) in extraValues) validator.allowExtraValue(pointer, value)
        for ((type, schemaType) in typeAliases) validator.aliasType(type, schemaType)
        for ((version, schemaVersion) in versionAliases) validator.aliasVersion(version, schemaVersion)
        validator.unknownKeysAsWarnings = unknownKeysAsWarnings
    }
}
