package de.ytab.youtube

import java.io.IOException
import org.json.JSONObject

class ChannelUnavailableException : IOException("Channel no longer available")

sealed class VideoRestriction(message: String) : IOException(message)

class VideoUnavailableException : VideoRestriction("Video no longer available")

enum class AccessReason {
    Membership,
    Age,
    Private,
    SignIn,
    Verification,
    ChannelClosed,
    Region,
    Purchase,
    Premium,
    Copyright,
    RestrictedMode,
    Upcoming,
    LiveOffline,
    NotPlayable,
}

class VideoAccessException(val reason: AccessReason) : VideoRestriction(reason.name)

/**
 * Only an explicit provider removal can change a local record. Network errors, playback
 * restrictions, an empty page or a sign-in prompt say nothing about whether an item exists.
 */
internal fun removedChannel(root: JSONObject): Boolean {
    if (root.path("metadata", "channelMetadataRenderer") != null) return false
    return root.optJSONArray("alerts").objects().any {
        val alert = it.path("alertRenderer")
        val message = alert.path("text").caption().trim().lowercase()
        alert.str("type") == "ERROR" &&
            (message.trimEnd('.') in
                setOf(
                    "this channel does not exist",
                    "this account does not exist",
                    "this channel was deleted",
                    "this channel has been deleted",
                ) ||
                message.startsWith("this account has been terminated") ||
                message.startsWith("this channel has been terminated") ||
                message.startsWith("this account has been closed"))
    }
}

private val removals =
    listOf(
        "this video has been removed",
        "this video was removed",
        "this video has been deleted",
        "dieses video wurde entfernt",
        "dieses video wurde gelöscht",
        "dieses video wurde vom uploader entfernt",
        "dieses video wurde vom uploader gelöscht",
        "cette vidéo a été supprimée",
        "cette vidéo a été retirée",
        "este vídeo se ha retirado",
        "este video se ha eliminado",
        "este vídeo se ha eliminado",
        "se ha retirado este vídeo",
        "se ha eliminado este vídeo",
        "se ha quitado este video",
        "se retiró este video",
        "el usuario ha eliminado este vídeo",
    )

/**
 * Read only structured playback refusals, never the title, badges or description. Unknown source
 * errors leave the alternate player available. A final refusal is distinct from a network error.
 */
internal fun checkVideoAccess(response: JSONObject, lastSource: Boolean = false) {
    val status = response.path("playabilityStatus") ?: return
    val code = status.str("status")
    val reason =
        when (code) {
            "AGE_CHECK_REQUIRED",
            "AGE_VERIFICATION_REQUIRED" -> AccessReason.Age
            "LIVE_STREAM_OFFLINE" ->
                if (response.path("videoDetails")?.optBoolean("isUpcoming") == true)
                    AccessReason.Upcoming
                else AccessReason.LiveOffline
            "LOGIN_REQUIRED",
            "UNPLAYABLE",
            "ERROR" -> {
                if (removedVideo(response)) throw VideoUnavailableException()
                status.accessReason(code)
                    ?: if (lastSource && response.path("streamingData") == null)
                        AccessReason.NotPlayable
                    else null
            }
            else -> null
        }
    if (reason != null) throw VideoAccessException(reason)
}

private fun JSONObject.accessReason(code: String): AccessReason? {
    // The same age gate arrives with different sign-in text depending on the request language.
    if (code == "LOGIN_REQUIRED" && optInt("desktopLegacyAgeGateReason") == 1)
        return AccessReason.Age
    if (path("errorScreen", "playerCaptchaViewModel") != null) return AccessReason.Verification
    val text =
        reasons(includeMessages = true)
            .joinToString(" ")
            .lowercase()
            .replace('’', '\'')
            .replace(' ', ' ')
    fun mentions(vararg phrases: String) = phrases.any { it in text }
    return when {
        mentions(
            "restricted mode",
            "eingeschränkte modus",
            "eingeschränkter modus",
            "eingeschränkten modus",
            "eingeschränktem modus",
            "mode restreint",
            "modo restringido",
        ) -> AccessReason.RestrictedMode
        mentions(
            "private video",
            "video is private",
            "privates video",
            "video ist privat",
            "vidéo privée",
            "vidéo est privée",
            "vídeo privado",
            "video privado",
            "es privado",
        ) -> AccessReason.Private
        mentions(
            "confirm your age",
            "verify your age",
            "age-restricted",
            "inappropriate for some users",
            "für einige nutzer unangemessen",
            "alter bestätigen",
            "alter zu bestätigen",
            "altersbeschränkung",
            "altersbestätigung",
            "confirmer votre âge",
            "limite d'âge",
            "confirma tu edad",
            "confirmar tu edad",
            "restricción de edad",
        ) -> AccessReason.Age
        mentions(
            "members only",
            "members-only",
            "members of this channel",
            "channel members",
            "join this channel",
            "channel membership",
            "kanalmitglied",
            "mitgliedschaft",
            "mitglieder",
            "mitglied dieses kanals",
            "mitglied werden",
            "membres de cette chaîne",
            "aux membres",
            "rejoignez cette chaîne",
            "miembros del canal",
            "miembros de este canal",
            "solo para miembros",
            "sólo para miembros",
            "спонсорів каналу",
            "спонсоров канала",
        ) -> AccessReason.Membership
        mentions(
            "not a bot",
            "kein bot",
            "kein roboter",
            "pas un robot",
            "no eres un robot",
            "no eres un bot",
        ) -> AccessReason.Verification
        mentions(
            "this video is no longer available because the youtube account",
            "this account has been terminated",
            "this account has been closed",
            "this channel has been terminated",
            "dieses video ist nicht mehr verfügbar, weil das youtube-konto",
            "dieses konto wurde gekündigt",
            "ce compte a été clôturé",
            "ce compte a été fermé",
            "esta cuenta se ha cancelado",
            "se ha cancelado esta cuenta",
        ) -> AccessReason.ChannelClosed
        mentions(
            "your country",
            "your region",
            "deinem land",
            "ihrem land",
            "deiner region",
            "votre pays",
            "votre région",
            "tu país",
            "tu región",
        ) -> AccessReason.Region
        mentions("youtube music premium", "youtube premium", "music premium") ->
            AccessReason.Premium
        mentions(
            "requires payment",
            "requires a payment",
            "payment required",
            "purchase this",
            "rent or buy",
            "kostenpflichtig",
            "zahlung erforderlich",
            "kaufen oder ausleihen",
            "paiement",
            "acheter ou louer",
            "requiere pago",
            "comprar o alquilar",
        ) -> AccessReason.Purchase
        mentions("copyright", "urheberrecht", "droits d'auteur", "derechos de autor") ->
            AccessReason.Copyright
        mentions(
            "this content isn't available, try again later",
            "dieser inhalt ist nicht verfügbar. versuche es später",
            "ce contenu n'est pas disponible. réessayez plus tard",
            "este contenido no está disponible. inténtalo de nuevo más tarde",
        ) -> AccessReason.NotPlayable
        code == "LOGIN_REQUIRED" -> AccessReason.SignIn
        else -> null
    }
}

internal fun removedVideo(response: JSONObject): Boolean {
    val status = response.path("playabilityStatus")
    if (status.str("status") !in setOf("ERROR", "UNPLAYABLE")) return false
    return status.reasons().any { reason ->
        removals.any { reason.trim().startsWith(it, ignoreCase = true) }
    }
}

private fun JSONObject?.reasons(includeMessages: Boolean = false): List<String> {
    val error = path("errorScreen", "playerErrorMessageRenderer")
    val interstitial =
        path("errorScreen", "playerInterstitialRenderer", "content", "interstitialViewModel")
    return buildList {
        add(str("reason"))
        add(error.path("reason").caption())
        add(error.path("subreason").caption())
        add(interstitial.path("title").caption())
        add(interstitial.path("description").caption())
        if (!includeMessages) return@buildList
        add(str("reasonTitle"))
        val messages = this@reasons?.optJSONArray("messages") ?: return@buildList
        for (i in 0 until messages.length()) add(messages.optString(i))
    }
}
