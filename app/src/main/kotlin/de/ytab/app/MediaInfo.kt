package de.ytab.app

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.*
import coil3.compose.AsyncImage
import de.ytab.playback.NowPlaying
import de.ytab.youtube.*

@Composable
internal fun ChannelInformation(
    vm: MainModel,
    pages: ChannelPages,
    info: ChannelInfo,
    modifier: Modifier,
) {
    val about = pages.about
    val description = about?.description.orEmpty().ifBlank { info.description }
    val links = about?.links.orEmpty()
    BoxWithConstraints(modifier) {
        val content =
            Modifier.fillMaxWidth().scrollWithFade().padding(horizontal = 16.dp, vertical = 14.dp)
        if (maxWidth >= 760.dp && description.isNotBlank()) {
            Row(content, horizontalArrangement = Arrangement.spacedBy(32.dp)) {
                Column(Modifier.weight(1.3f)) {
                    ChannelDescription(description)
                    ChannelLinks(vm, links)
                }
                Column(Modifier.weight(1f)) {
                    ChannelFacts(pages, info, divider = false)
                    Keywords(info.keywords)
                    Artwork(info.avatar, info.banner, R.string.banner)
                }
            }
        } else {
            Column(content) {
                if (description.isNotBlank()) ChannelDescription(description)
                ChannelFacts(pages, info, divider = description.isNotBlank())
                ChannelLinks(vm, links)
                Keywords(info.keywords)
                Artwork(info.avatar, info.banner, R.string.banner)
            }
        }
    }
}

@Composable
private fun ChannelDescription(text: String) {
    SelectionContainer { Text(text, fontSize = 14.sp, lineHeight = 21.sp) }
}

@Composable
private fun ChannelFacts(pages: ChannelPages, info: ChannelInfo, divider: Boolean) {
    val about = pages.about
    if (about == null && !info.hasAboutPage && info.handle.isBlank() && info.subscribers.isBlank())
        return
    InfoHeading(R.string.channel_facts, divider)
    SelectionContainer {
        Column {
            ChannelStat(Icons.Default.AccountCircle, info.handle)
            ChannelStat(
                Icons.Default.PeopleOutline,
                about?.subscribers.orEmpty().ifBlank { info.subscribers },
            )
            ChannelStat(Icons.Default.PlayCircleOutline, about?.videos)
            ChannelStat(Icons.Default.Visibility, about?.views)
            ChannelStat(Icons.Default.CalendarToday, about?.joined)
            ChannelStat(Icons.Default.Public, about?.country)
        }
    }
    if (pages.aboutFailed) {
        Text(
            stringResource(R.string.channel_more_error),
            fontSize = 13.sp,
            modifier = Modifier.padding(top = 8.dp),
        )
        TextButton({ pages.loadAbout(refresh = true) }) { Text(stringResource(R.string.retry)) }
    } else if (info.hasAboutPage && about == null) DetailsLoading()
}

@Composable
private fun ChannelLinks(vm: MainModel, links: List<ChannelLink>) {
    if (links.isEmpty()) return
    val context = LocalContext.current
    InfoHeading(R.string.channel_links)
    for (link in links) {
        Row(
            Modifier.fillMaxWidth()
                .clickable(role = Role.Button) { openInBrowser(context, link.url, vm) }
                .heightIn(min = 48.dp)
                .padding(vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f).padding(end = 12.dp)) {
                Text(
                    link.title,
                    fontSize = 14.sp,
                    lineHeight = 19.sp,
                    fontWeight = FontWeight.Medium,
                )
                if (
                    !link.title
                        .removePrefix("www.")
                        .equals(link.host.removePrefix("www."), ignoreCase = true)
                )
                    Text(
                        link.host,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        fontSize = 12.sp,
                    )
            }
            Icon(
                Icons.AutoMirrored.Filled.OpenInNew,
                null,
                Modifier.size(19.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun ChannelStat(icon: ImageVector, value: String?) {
    if (value.isNullOrBlank()) return
    Row(
        Modifier.fillMaxWidth().padding(vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, Modifier.size(19.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, Modifier.padding(start = 14.dp), fontSize = 14.sp, lineHeight = 20.sp)
    }
}

@Composable
internal fun VideoInformation(vm: MainModel, now: NowPlaying, details: VideoDetails?) {
    val video = now.video ?: return
    val base = now.streams?.facts
    val extra by
        produceState<VideoFacts?>(null, video.id, base) {
            if (base != null && (base.category.isBlank() || base.visibility == null))
                value = vm.videoFacts(video.id)
        }
    val category = extra?.category.orEmpty().ifBlank { base?.category.orEmpty() }
    val visibility =
        when {
            base?.visibility == Visibility.Private || extra?.visibility == Visibility.Private ->
                Visibility.Private
            details?.unlisted == true -> Visibility.Unlisted
            else -> extra?.visibility ?: base?.visibility
        }
    val license = details?.license
    if (category.isNotBlank() || visibility != null || license != null) {
        InfoHeading(R.string.video_facts)
        SelectionContainer {
            Column {
                if (category.isNotBlank()) Fact(R.string.video_category, categoryLabel(category))
                if (visibility != null)
                    Fact(
                        R.string.visibility,
                        stringResource(
                            when (visibility) {
                                Visibility.Public -> R.string.visibility_public
                                Visibility.Private -> R.string.visibility_private
                                Visibility.Unlisted -> R.string.visibility_unlisted
                            }
                        ),
                    )
                if (license != null)
                    Fact(
                        R.string.video_license,
                        when (license) {
                            is VideoLicense.Declared -> license.text
                            VideoLicense.Default -> stringResource(R.string.license_default)
                        },
                    )
            }
        }
    }
    Keywords(extra?.keywords.orEmpty().ifEmpty { base?.keywords.orEmpty() })
    Artwork(
        details?.avatar.orEmpty(),
        extra?.thumbnail.orEmpty().ifBlank {
            base?.thumbnail.orEmpty()
        },
        R.string.thumbnail,
    )
}

@Composable
internal fun InfoHeading(label: Int, divider: Boolean = true) {
    if (divider)
        HorizontalDivider(Modifier.padding(top = 15.dp, bottom = 12.dp), thickness = Dp.Hairline)
    Text(
        stringResource(label),
        Modifier.padding(bottom = 6.dp),
        fontWeight = FontWeight.Medium,
        fontSize = 15.sp,
    )
}

@Composable
private fun Fact(label: Int, value: String) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 5.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            stringResource(label),
            Modifier.weight(.37f),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            fontSize = 13.sp,
            lineHeight = 19.sp,
        )
        Text(value, Modifier.weight(.63f), fontSize = 14.sp, lineHeight = 19.sp)
    }
}

@Composable
private fun Keywords(tags: List<String>) {
    if (tags.isEmpty()) return
    val limit = 6
    var expanded by rememberSaveable(tags) { mutableStateOf(false) }
    InfoHeading(R.string.keywords)
    SelectionContainer {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            for (tag in if (expanded) tags else tags.take(limit)) {
                Text(
                    tag,
                    Modifier.background(
                            MaterialTheme.colorScheme.surfaceContainerHigh,
                            RoundedCornerShape(6.dp),
                        )
                        .padding(horizontal = 9.dp, vertical = 5.dp),
                    fontSize = 13.sp,
                    lineHeight = 18.sp,
                )
            }
        }
    }
    if (tags.size > limit)
        TextButton({ expanded = !expanded }, contentPadding = PaddingValues(horizontal = 4.dp)) {
            Text(
                if (expanded) stringResource(R.string.show_less)
                else stringResource(R.string.all_keywords, tags.size)
            )
            Icon(if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore, null)
        }
}

@Composable
private fun Artwork(avatar: String, image: String, label: Int) {
    if (avatar.isBlank() && image.isBlank()) return
    HorizontalDivider(Modifier.padding(top = 14.dp, bottom = 6.dp), thickness = Dp.Hairline)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(20.dp)) {
        if (image.isNotBlank()) Picture(image, label, profile = false)
        if (avatar.isNotBlank()) Picture(avatar, R.string.profile_image, profile = true)
    }
}

@Composable
private fun Picture(url: String, label: Int, profile: Boolean) {
    var open by remember(url) { mutableStateOf(false) }
    val caption = stringResource(label)
    Row(
        Modifier.clickable(role = Role.Button) { open = true }.padding(vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AsyncImage(
            url,
            null,
            if (profile) Modifier.size(38.dp).clip(CircleShape)
            else Modifier.size(68.dp, 38.dp).clip(VideoThumbnailShape),
            contentScale = ContentScale.Crop,
        )
        Text(caption, Modifier.padding(start = 9.dp), fontSize = 13.sp)
    }
    if (open)
        ChoiceDialog(label, { open = false }, maxWidth = 800.dp, scroll = false) {
            var failed by remember { mutableStateOf(false) }
            if (failed) Text(stringResource(R.string.image_failed), Modifier.padding(16.dp))
            else
                AsyncImage(
                    url,
                    caption,
                    Modifier.fillMaxWidth().heightIn(min = 72.dp, max = 600.dp),
                    contentScale = ContentScale.Fit,
                    onError = { failed = true },
                )
        }
}
