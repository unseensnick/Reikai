package eu.kanade.presentation.browse

import androidx.compose.foundation.layout.offset
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TooltipAnchorPosition
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults.rememberTooltipPositionProvider
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.dp
import eu.kanade.presentation.browse.components.BaseSourceItem
import eu.kanade.tachiyomi.ui.browse.source.browse.BrowseSourceViewModel.Listing
import mihon.icons.materialsymbols.MaterialSymbols
import mihon.icons.materialsymbols.rounded.Keep
import mihon.icons.materialsymbols.rounded.Schedule
import mihon.icons.materialsymbols.roundedfilled.Keep
import reikai.domain.source.SourceLatestButtonStyle
import tachiyomi.domain.source.model.Pin
import tachiyomi.domain.source.model.Source
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.material.SECONDARY_ALPHA
import tachiyomi.presentation.core.i18n.stringResource

// RK --> the list itself moved to reikai.presentation.browse.source, which draws one sectioned list
//     of manga and light-novel sources together; the sectioning it used to do lives there too. What
//     stays here is the manga row, which that list still draws.
// RK <--

@Composable
fun SourceItem(
    source: Source,
    onClickItem: (Source, Listing) -> Unit,
    onLongClickItem: (Source) -> Unit,
    onClickPin: (Source) -> Unit,
    modifier: Modifier = Modifier,
    // RK --> the shared list's badges, its row title and language line, and how it draws Latest
    badge: @Composable () -> Unit = {},
    title: String = source.name,
    languageLabel: String? = null,
    latestButton: SourceLatestButtonStyle = SourceLatestButtonStyle.TEXT,
    // RK <--
) {
    BaseSourceItem(
        modifier = modifier,
        source = source,
        onClickItem = { onClickItem(source, Listing.Popular) },
        onLongClickItem = { onLongClickItem(source) },
        badge = badge,
        // RK -->
        title = title,
        languageLabel = languageLabel,
        // RK <--
        action = {
            if (source.supportsLatest) {
                // RK: shared with novel rows
                SourceLatestButton(latestButton, onClick = { onClickItem(source, Listing.Latest) })
            }
            SourcePinButton(
                isPinned = Pin.Pinned in source.pin,
                onClick = { onClickPin(source) },
            )
        },
    )
}

// RK --> SourceItem's Latest button, lifted out so the novel source row draws the same one
@Composable
fun SourceLatestButton(style: SourceLatestButtonStyle, onClick: () -> Unit) {
    val label = stringResource(MR.strings.latest)
    when (style) {
        SourceLatestButtonStyle.TEXT -> TextButton(onClick = onClick) {
            Text(
                text = label,
                style = LocalTextStyle.current.copy(
                    color = MaterialTheme.colorScheme.primary,
                ),
            )
        }
        SourceLatestButtonStyle.ICON -> TooltipBox(
            positionProvider = rememberTooltipPositionProvider(TooltipAnchorPosition.Above),
            tooltip = { PlainTooltip { Text(label) } },
            state = rememberTooltipState(),
            // Overlaps the pin's empty touch margin, so the two icons sit closer and the name gains the room.
            modifier = Modifier.layout { measurable, constraints ->
                val button = measurable.measure(constraints)
                layout(button.width - 8.dp.roundToPx(), button.height) { button.placeRelative(0, 0) }
            },
            focusable = false,
        ) {
            IconButton(onClick = onClick) {
                Icon(
                    imageVector = MaterialSymbols.Rounded.Schedule,
                    tint = MaterialTheme.colorScheme.primary,
                    contentDescription = label,
                )
            }
        }
        SourceLatestButtonStyle.HIDDEN -> Unit
    }
}
// RK <--

@Composable
fun SourcePinButton( // RK: public, the novel source row draws it too
    isPinned: Boolean,
    onClick: () -> Unit,
) {
    val icon = if (isPinned) MaterialSymbols.RoundedFilled.Keep else MaterialSymbols.Rounded.Keep
    val tint = if (isPinned) {
        MaterialTheme.colorScheme.primary
    } else {
        MaterialTheme.colorScheme.onBackground.copy(
            alpha = SECONDARY_ALPHA,
        )
    }
    val description = if (isPinned) MR.strings.action_unpin else MR.strings.action_pin
    IconButton(onClick = onClick) {
        Icon(
            imageVector = icon,
            // RK: the pin is drawn about 1dp low in its own box, so it hung below the Latest button
            modifier = Modifier.offset(y = (-1).dp),
            tint = tint,
            contentDescription = stringResource(description),
        )
    }
}

// RK: SourceOptionsDialog moved to EntrySourceOptionsDialog, SourceUiModel to SourcesListItem
