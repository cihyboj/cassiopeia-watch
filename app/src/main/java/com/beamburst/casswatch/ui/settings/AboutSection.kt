package com.beamburst.casswatch.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import com.beamburst.casswatch.BuildConfig
import com.beamburst.casswatch.R
import com.beamburst.casswatch.theme.Spacing
import com.beamburst.casswatch.ui.common.AppCard
import com.beamburst.casswatch.ui.common.AppText
import timber.log.Timber

/** App version plus links to the privacy policy and the source code (required by Play). */
@Composable
fun AboutSection(modifier: Modifier = Modifier) {
    val uriHandler = LocalUriHandler.current
    val privacyUrl = stringResource(R.string.about_privacy_policy_url)
    val sourceUrl = stringResource(R.string.about_source_code_url)
    // openUri throws when no app can open a web link.
    val open: (String) -> Unit = { url ->
        runCatching { uriHandler.openUri(url) }.onFailure { Timber.w(it, "Cannot open %s", url) }
    }

    AppCard(modifier = modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(Spacing.lg)) {
            AppText(
                text = stringResource(R.string.about_title),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            AppText(
                text = stringResource(R.string.about_version, BuildConfig.VERSION_NAME),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = Spacing.xxs, bottom = Spacing.sm),
            )
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
            ) {
                OutlinedButton(onClick = { open(privacyUrl) }) {
                    AppText(text = stringResource(R.string.about_privacy_policy))
                }
                OutlinedButton(onClick = { open(sourceUrl) }) {
                    AppText(text = stringResource(R.string.about_source_code))
                }
            }
        }
    }
}
