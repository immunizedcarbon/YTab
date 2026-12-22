package de.ytab.app

import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import de.ytab.playback.ErrorKind
import de.ytab.playback.Phase
import de.ytab.playback.Playback
import de.ytab.youtube.AccessReason

@get:StringRes
internal val AccessReason.messageId: Int
    get() =
        when (this) {
            AccessReason.Membership -> R.string.members_only
            AccessReason.Age -> R.string.access_age
            AccessReason.Private -> R.string.access_private
            AccessReason.SignIn -> R.string.access_login
            AccessReason.Verification -> R.string.access_verification
            AccessReason.ChannelClosed -> R.string.access_channel_closed
            AccessReason.Region -> R.string.access_region
            AccessReason.Purchase -> R.string.access_purchase
            AccessReason.Premium -> R.string.access_premium
            AccessReason.Copyright -> R.string.access_rights
            AccessReason.RestrictedMode -> R.string.access_mode
            AccessReason.Upcoming -> R.string.access_upcoming
            AccessReason.NotPlayable -> R.string.access_unplayable
            AccessReason.LiveOffline -> R.string.access_live
        }

/** Full and compact players must agree about why playback stopped. */
@get:StringRes
internal val Phase.notice: Int?
    get() =
        when (this) {
            Phase.WaitingForNetwork -> R.string.waiting
            is Phase.Recovering ->
                if (reason == ErrorKind.Network) R.string.reconnecting
                else R.string.playback_retrying
            is Phase.Failed ->
                when (val error = reason) {
                    is ErrorKind.Restricted -> error.access.messageId
                    ErrorKind.Unavailable -> R.string.video_unavailable
                    ErrorKind.RateLimit -> R.string.playback_limited
                    ErrorKind.Network -> R.string.playback_network
                    ErrorKind.Decoder -> R.string.playback_decoder
                    ErrorKind.Expired -> R.string.playback_expired
                    ErrorKind.Source -> R.string.playback_failed
                }
            else -> null
        }

@Composable
internal fun PlaybackNotice(
    phase: Phase,
    @StringRes label: Int,
    session: Playback,
    canAdvance: Boolean,
) {
    val error = (phase as? Phase.Failed)?.reason
    val icon =
        when (error) {
            is ErrorKind.Restricted ->
                when (error.access) {
                    AccessReason.Upcoming -> Icons.Default.Schedule
                    AccessReason.LiveOffline -> Icons.Default.LiveTv
                    AccessReason.NotPlayable -> Icons.Default.VideocamOff
                    else -> Icons.Default.Lock
                }
            ErrorKind.RateLimit,
            ErrorKind.Expired -> Icons.Default.Schedule
            ErrorKind.Network -> Icons.Default.CloudOff
            ErrorKind.Unavailable,
            ErrorKind.Source,
            ErrorKind.Decoder -> Icons.Default.VideocamOff
            null ->
                if (phase == Phase.WaitingForNetwork) Icons.Default.CloudOff else Icons.Default.Sync
        }
    Row(
        Modifier.padding(horizontal = 12.dp)
            .background(Color.Black.copy(.8f), RoundedCornerShape(VideoCorner))
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, Modifier.size(18.dp))
        Text(
            stringResource(label),
            Modifier.weight(1f, fill = false).padding(start = 8.dp),
            fontSize = 14.sp,
            lineHeight = 18.sp,
            textAlign = TextAlign.Center,
        )
        if (error?.manualRetry == true)
            PlayerIcon(Icons.Default.Refresh, R.string.retry, session::toggle)
        if (error != null && canAdvance)
            PlayerIcon(Icons.Default.SkipNext, R.string.next) { session.next() }
    }
}
