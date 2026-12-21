package org.agentos.agent.home.ui.cards

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import org.agentos.agent.home.cards.LiveCards
import org.agentos.agent.home.design.Backdrop
import org.agentos.agent.home.design.GlassSurface
import org.agentos.agent.home.design.Scrim
import org.agentos.agent.home.design.TakuIcon
import org.agentos.agent.home.design.TakuIcons
import org.agentos.agent.home.design.TakuSize
import org.agentos.agent.home.design.TakuSpacing
import org.agentos.agent.home.design.TakuTheme
import org.agentos.agent.home.design.rememberAppear

/**
 * Saying in words what a card should be or how it should change, without a voice session: one glass sheet above the
 * keyboard with a text field and a send button. What is sent is a draft request, the same one Taku Live makes.
 * A refusal stays in the sheet with what was typed.
 */
@Composable
internal fun CardPromptSheet(shaping: CardShaping, backdrop: Backdrop?) {
  val prompt = shaping.prompt ?: return
  val words = rememberCardWords()
  val colors = TakuTheme.colors
  val type = TakuTheme.type
  val appear = rememberAppear(prompt)
  var text by remember(prompt) { mutableStateOf("") }
  var error by remember(prompt) { mutableStateOf<String?>(null) }
  val focus = remember { FocusRequester() }
  val ready = text.isNotBlank()
  val send = { if (ready) error = shaping.submit(text) }
  BackHandler { shaping.closePrompt() }
  LaunchedEffect(prompt) { focus.requestFocus() }
  Scrim(appear, { shaping.closePrompt() }, color = colors.scrimLight) {
    GlassSurface(
      backdrop,
      Modifier
        .align(Alignment.BottomCenter)
        .windowInsetsPadding(WindowInsets.ime.union(WindowInsets.navigationBars))
        .padding(TakuSpacing.gutter)
        .fillMaxWidth()
        .graphicsLayer { alpha = appear; translationY = (1f - appear) * TakuSpacing.xl.toPx() }
        // A tap on the sheet is not a tap on the scrim.
        .clickable(remember { MutableInteractionSource() }, indication = null) {},
    ) {
      Column(verticalArrangement = Arrangement.spacedBy(TakuSpacing.sm), modifier = Modifier.padding(TakuSpacing.lg)) {
        BasicText(words.promptTitle(prompt.title), style = type.bodySm.copy(color = colors.textSecondary), maxLines = 1)
        Row(horizontalArrangement = Arrangement.spacedBy(TakuSpacing.md), verticalAlignment = Alignment.Bottom) {
          BasicTextField(
            value = text,
            onValueChange = { text = it.take(LiveCards.MAX_PROMPT); error = null },
            textStyle = type.bodyLg.copy(color = colors.textPrimary),
            cursorBrush = SolidColor(colors.icon),
            maxLines = 5,
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences, imeAction = ImeAction.Send),
            keyboardActions = KeyboardActions(onSend = { send() }),
            modifier = Modifier.weight(1f).focusRequester(focus),
            decorationBox = { field ->
              Box(Modifier.heightIn(min = TakuSize.control), contentAlignment = Alignment.CenterStart) {
                if (text.isEmpty()) BasicText(if (prompt.cardId == null) words.promptNewHint else words.promptChangeHint, style = type.bodyLg.copy(color = colors.textPlaceholder))
                field()
              }
            },
          )
          Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier.size(TakuSize.control).clip(CircleShape).background(if (ready) colors.accentSend else colors.fillControl)
              .clickable(enabled = ready, onClick = send).semantics { contentDescription = words.send; role = Role.Button },
          ) { TakuIcon(TakuIcons.ArrowUp, 18.dp, tint = if (ready) colors.icon else colors.iconDisabled) }
        }
        error?.let { BasicText(it, style = type.bodySm.copy(color = colors.accentDestructive)) }
      }
    }
  }
}
