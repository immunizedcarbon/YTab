package de.ytab.app

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cancel
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Use the same underline, focus color and touch target for editors, filters and seek fields. */
@Composable
internal fun FormField(
    state: TextFieldState,
    label: Int,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    errorLabel: Int? = null,
    numberLimit: Int? = null,
    imeAction: ImeAction = ImeAction.Done,
    onDone: (() -> Unit)? = null,
) {
    val colors = MaterialTheme.colorScheme
    val caption = stringResource(label)
    val warning = errorLabel?.let { stringResource(it) }
    val numeric = numberLimit != null
    var focused by remember { mutableStateOf(false) }
    val line by
        animateColorAsState(
            when {
                warning != null -> colors.error
                focused -> colors.primary
                else -> colors.outline.copy(alpha = .55f)
            },
            label = "input focus",
        )
    val filter =
        remember(numberLimit) {
            InputTransformation {
                val text = asCharSequence()
                if (
                    text.length > 4096 ||
                        '\u0000' in text ||
                        (numberLimit != null &&
                            text.isNotEmpty() &&
                            (text.length > numberLimit.toString().length ||
                                !text.all(Char::isDigit) ||
                                text.toString().toIntOrNull() !in 0..numberLimit))
                )
                    revertAllChanges()
            }
        }
    Column(modifier) {
        BasicTextField(
            state,
            Modifier.fillMaxWidth()
                .onFocusChanged { focused = it.isFocused }
                .semantics {
                    contentDescription = caption
                    if (warning != null) error(warning)
                }
                .drawBehind {
                    val stroke = (if (focused) 2.dp else 1.dp).toPx()
                    val y = size.height - stroke / 2
                    drawLine(line, Offset(0f, y), Offset(size.width, y), stroke)
                },
            inputTransformation = filter,
            lineLimits = TextFieldLineLimits.SingleLine,
            textStyle =
                MaterialTheme.typography.bodyLarge.copy(
                    color = colors.onSurface,
                    fontSize = if (numeric) 20.sp else 16.sp,
                    textAlign = if (numeric) TextAlign.Center else TextAlign.Start,
                ),
            cursorBrush = SolidColor(colors.primary),
            keyboardOptions =
                KeyboardOptions(
                    keyboardType = if (numeric) KeyboardType.Number else KeyboardType.Text,
                    imeAction = imeAction,
                ),
            onKeyboardAction = onDone?.let { action -> KeyboardActionHandler { action() } },
            decorator = { input ->
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 52.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (icon != null) {
                        Icon(
                            icon,
                            null,
                            Modifier.padding(start = 4.dp, end = 12.dp).size(22.dp),
                            tint = if (focused) colors.primary else colors.onSurfaceVariant,
                        )
                    }
                    Column(
                        Modifier.weight(1f).padding(vertical = 6.dp),
                        horizontalAlignment =
                            if (numeric) Alignment.CenterHorizontally else Alignment.Start,
                    ) {
                        if (numeric)
                            Text(
                                caption,
                                Modifier.clearAndSetSemantics {},
                                color = colors.onSurfaceVariant,
                                fontSize = 12.sp,
                                lineHeight = 16.sp,
                                textAlign = TextAlign.Center,
                            )
                        Box(Modifier.fillMaxWidth(), propagateMinConstraints = true) {
                            if (!numeric && state.text.isEmpty())
                                Text(
                                    caption,
                                    Modifier.clearAndSetSemantics {},
                                    color = colors.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            input()
                        }
                    }
                    if (!numeric && state.text.isNotEmpty())
                        IconButton(onClick = state::clearText) {
                            Icon(
                                Icons.Default.Cancel,
                                stringResource(R.string.clear),
                                Modifier.size(20.dp),
                                tint = colors.onSurfaceVariant,
                            )
                        }
                }
            },
        )
        if (warning != null)
            Text(
                warning,
                Modifier.padding(top = 6.dp, start = 4.dp),
                color = colors.error,
                fontSize = 13.sp,
                lineHeight = 18.sp,
            )
    }
}
