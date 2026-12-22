package de.ytab.app

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource

/** YouTube sends English category names even for localized player requests. */
@Composable
internal fun categoryLabel(category: String): String =
    when (category) {
        "Film & Animation" -> stringResource(R.string.cat_film)
        "Autos & Vehicles" -> stringResource(R.string.cat_cars)
        "Music" -> stringResource(R.string.cat_music)
        "Pets & Animals" -> stringResource(R.string.cat_animals)
        "Sports" -> stringResource(R.string.cat_sports)
        "Travel & Events" -> stringResource(R.string.cat_travel)
        "Gaming" -> stringResource(R.string.cat_gaming)
        "People & Blogs" -> stringResource(R.string.cat_people)
        "Comedy" -> stringResource(R.string.cat_comedy)
        "Entertainment" -> stringResource(R.string.cat_entertainment)
        "News & Politics" -> stringResource(R.string.cat_news)
        "Howto & Style" -> stringResource(R.string.cat_style)
        "Education" -> stringResource(R.string.cat_education)
        "Science & Technology" -> stringResource(R.string.cat_science)
        "Nonprofits & Activism" -> stringResource(R.string.cat_nonprofit)
        else -> category
    }
