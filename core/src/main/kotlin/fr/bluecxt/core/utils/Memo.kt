// Copyright bluecxt
// SPDX-License-Identifier: Apache-2.0
package fr.bluecxt.core.utils

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject

// `memo` libre introduit par extensions-lib 17 : il remplace `internalData`, qui n'est plus
// lisible. C'est l'unique transport autorisé pour les payloads maison d'un hoster ou d'une vidéo.
// Les clés du socle sont réservées, les extensions utilisent les leurs.

/** `memo` vide, partagé pour éviter une allocation par hoster et par vidéo. */
val EMPTY_MEMO: JsonObject = JsonObject(emptyMap())

/** Clé marquant une vidéo dont l'extraction a échoué. */
const val MEMO_KEY_IS_ERROR: String = "isError"

/** Clé `memo` de l'URL ou de l'identifiant porté par un hoster. */
const val MEMO_KEY_URL: String = "url"

/** Clé `memo` de la langue d'un hoster. */
const val MEMO_KEY_LANG: String = "lang"

/** Clé `memo` du type d'entrée porté par un hoster. */
const val MEMO_KEY_TYPE: String = "type"

/** `memo` d'une vidéo en erreur : le tri s'appuie dessus pour la reléguer en fin de liste. */
val ERROR_MEMO: JsonObject = buildJsonObject { put(MEMO_KEY_IS_ERROR, JsonPrimitive(true)) }

/** Indique si ce `memo` marque une extraction en échec. */
fun JsonObject.isErrorMemo(): Boolean = (this[MEMO_KEY_IS_ERROR] as? JsonPrimitive)?.booleanOrNull == true

/** Construit un `memo` ne contenant qu'une chaîne, sous [key]. */
fun memoOf(key: String, value: String): JsonObject = JsonObject(mapOf(key to JsonPrimitive(value)))

/** Construit un `memo` hétérogène à partir de valeurs déjà sérialisées. */
fun memoOf(vararg entries: Pair<String, JsonElement>): JsonObject = JsonObject(entries.associate { (key, value) -> key to value })

/** Construit un `memo` ne contenant que du texte. */
fun stringMemo(vararg entries: Pair<String, String>): JsonObject = JsonObject(
    entries.associate { (key, value) -> key to JsonPrimitive(value) },
)

/** Lit la chaîne stockée sous [key], vide si elle est absente. */
fun JsonObject.memoString(key: String): String = (this[key] as? JsonPrimitive)?.contentOrNull.orEmpty()

/** Lit l'entier stocké sous [key], [default] s'il est absent ou mal formé. */
fun JsonObject.memoInt(key: String, default: Int = 0): Int = (this[key] as? JsonPrimitive)?.contentOrNull?.toIntOrNull() ?: default

/** Encode [value] en objet `memo`. */
inline fun <reified T> Json.toMemo(value: T): JsonObject = encodeToJsonElement(value).jsonObject

/** Décode un `memo` complet en [T], `null` s'il est vide ou appartient à un autre format. */
inline fun <reified T> Json.fromMemo(memo: JsonObject): T? {
    if (memo.isEmpty()) return null
    return try {
        decodeFromJsonElement<T>(memo)
    } catch (_: SerializationException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    } catch (_: IllegalStateException) {
        null
    }
}

/** Décode la valeur stockée sous [key] en [T], `null` si elle est absente ou d'un autre format. */
inline fun <reified T> Json.fromMemo(memo: JsonObject, key: String): T? {
    val element = memo[key] ?: return null
    return try {
        decodeFromJsonElement<T>(element)
    } catch (_: SerializationException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    } catch (_: IllegalStateException) {
        null
    }
}
