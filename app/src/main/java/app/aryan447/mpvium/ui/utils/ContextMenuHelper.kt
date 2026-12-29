package app.aryan447.mpvium.ui.utils

import android.content.ClipData
import android.content.ClipDescription
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.changedToDown
import androidx.compose.ui.input.pointer.changedToUp
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.isTertiaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalTextToolbar
import androidx.compose.ui.platform.TextToolbar
import androidx.compose.ui.platform.TextToolbarStatus
import androidx.compose.ui.platform.nativeClipboardManager
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.getSelectedText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield

/**
 * State controller that programmatically displays the system text context menu ([TextToolbar])
 * for mouse interactions, which (unlike touch events) are not fully handled out of the box.
 *
 * See [Modifier.textFieldContextMenu] for supported mouse gestures and behavior details.
 */
class TextFieldContextMenuController(
  private val textToolbar: TextToolbar,
  private val clipboard: Clipboard,
  private val scope: CoroutineScope,
  private val resolveText: (ClipData) -> String,
  private val getValue: () -> TextFieldValue,
  private val setValue: (TextFieldValue) -> Unit,
  private val getReadOnly: () -> Boolean,
) {
  internal val focusRequester = FocusRequester()
  internal var bounds: Rect = Rect.Zero

  internal val currentSelection: TextRange
    get() = getValue().selection

  val value: TextFieldValue
    get() = getValue()

  val onValueChange: (TextFieldValue) -> Unit = { newValue ->
    val oldValue = getValue()
    val textChanged = newValue.text != oldValue.text
    val selectionChanged = newValue.selection != oldValue.selection

    // When a text field gains focus, the IME may emit a redundant onValueChange callback
    // with identical text and selection (~100ms later). Ignore these no-op callbacks,
    // otherwise a newly opened menu immediately closes.
    // Dismiss the menu only when the text changes or the selection collapses.
    // If Android Smart Text Selection (TextClassifier) asynchronously expands a non-empty
    // selection after a double-click while the menu is already shown, keep it open
    // and refresh the menu items for the updated selection instead.
    if (textChanged || (selectionChanged && newValue.selection.collapsed)) {
      hide()
    } else if (selectionChanged && textToolbar.status == TextToolbarStatus.Shown) {
      scope.launch {
        yield()
        show(newValue)
      }
    }

    setValue(newValue)
  }

  fun show(targetValue: TextFieldValue = getValue()) {
    focusRequester.requestFocus()

    val canEdit = !getReadOnly()
    val hasSelection = !targetValue.selection.collapsed
    val hasText = targetValue.text.isNotEmpty()
    val description = clipboard.nativeClipboardManager.primaryClipDescription
    val canPaste = description?.hasMimeType(ClipDescription.MIMETYPE_TEXT_PLAIN) == true ||
      description?.hasMimeType(ClipDescription.MIMETYPE_TEXT_HTML) == true

    textToolbar.showMenu(
      rect = bounds,
      onCopyRequested = if (hasSelection) ::copy else null,
      onCutRequested = if (hasSelection && canEdit) ::cut else null,
      onPasteRequested = if (canPaste && canEdit) ::paste else null,
      onSelectAllRequested = if (hasText && targetValue.selection.length != targetValue.text.length) ::selectAll else null
    )
  }

  fun hide() {
    textToolbar.hide()
  }

  fun copy() {
    val selected = getValue().getSelectedText().text
    scope.launch {
      clipboard.setClipEntry(ClipEntry(ClipData.newPlainText(null, selected)))
    }
    hide()
  }

  fun cut() {
    if (getReadOnly()) return
    val current = getValue()
    val selected = current.getSelectedText().text
    val min = current.selection.min
    val max = current.selection.max
    scope.launch {
      clipboard.setClipEntry(ClipEntry(ClipData.newPlainText(null, selected)))
    }
    setValue(
      current.copy(
        text = current.text.removeRange(min, max),
        selection = TextRange(min)
      )
    )
    hide()
  }

  fun paste() {
    if (getReadOnly()) return
    focusRequester.requestFocus()
    scope.launch {
      val clipEntry = clipboard.getClipEntry() ?: return@launch
      val pastedText = resolveText(clipEntry.clipData)
      if (pastedText.isEmpty()) return@launch

      val current = getValue()
      val min = current.selection.min
      val max = current.selection.max
      setValue(
        current.copy(
          text = current.text.replaceRange(min, max, pastedText),
          selection = TextRange(min + pastedText.length)
        )
      )
    }
    hide()
  }

  fun selectAll() {
    val current = getValue()
    val updated = current.copy(selection = TextRange(0, current.text.length))
    setValue(updated)
    scope.launch {
      // "Select all" is typically followed by copying or cutting, so reopen the menu
      yield()
      show(updated)
    }
  }
}

/**
 * Creates and remembers a [TextFieldContextMenuController] bound to the current [TextFieldValue].
 *
 * Pass [TextFieldContextMenuController.onValueChange] to the text field so the toolbar is
 * dismissed only when the text or selection actually changes, ignoring no-op IME callbacks.
 *
 * Call this inside the same window/overlay scope as the text field (e.g., inside `AlertDialog`
 * or `ModalBottomSheet` content rather than above it), so it captures the active window's [LocalTextToolbar].
 */
@Composable
fun rememberTextFieldContextMenuController(
  value: TextFieldValue,
  onValueChange: (TextFieldValue) -> Unit,
  readOnly: Boolean,
): TextFieldContextMenuController {
  val textToolbar = LocalTextToolbar.current
  val clipboard = LocalClipboard.current
  val scope = rememberCoroutineScope()
  val context = LocalContext.current
  val currentValue by rememberUpdatedState(value)
  val currentOnValueChange by rememberUpdatedState(onValueChange)
  val currentReadOnly by rememberUpdatedState(readOnly)

  return remember(textToolbar, clipboard, scope, context) {
    TextFieldContextMenuController(
      textToolbar = textToolbar,
      clipboard = clipboard,
      scope = scope,
      resolveText = { clipData ->
        if (clipData.itemCount > 0) {
          clipData.getItemAt(0).coerceToText(context)?.toString().orEmpty()
        } else {
          ""
        }
      },
      getValue = { currentValue },
      setValue = { currentOnValueChange(it) },
      getReadOnly = { currentReadOnly }
    )
  }
}

/**
 * String-based overload of [rememberTextFieldContextMenuController] that bridges plain [String]
 * state with an internal [TextFieldValue] to track cursor position and text selection.
 *
 * Pass [TextFieldContextMenuController.value] and [TextFieldContextMenuController.onValueChange]
 * to the text field; external [onValueChange] is only invoked when the actual text changes.
 *
 * Call this inside the same window/overlay scope as the text field (e.g., inside `AlertDialog`
 * or `ModalBottomSheet` content rather than above it), so it captures the active window's [LocalTextToolbar].
 */
@Composable
fun rememberTextFieldContextMenuController(
  value: String,
  onValueChange: (String) -> Unit,
  readOnly: Boolean = false,
): TextFieldContextMenuController {
  var textFieldValueState by remember {
    mutableStateOf(TextFieldValue(text = value))
  }

  // Sync the internal TextFieldValue if the string changes externally (e.g., via a clear search button).
  val currentTextFieldValue = textFieldValueState.copy(text = value)
  if (currentTextFieldValue.text != textFieldValueState.text) {
    textFieldValueState = currentTextFieldValue.copy(
      selection = TextRange(
        currentTextFieldValue.selection.start.coerceAtMost(value.length),
        currentTextFieldValue.selection.end.coerceAtMost(value.length),
      )
    )
  }

  return rememberTextFieldContextMenuController(
    value = currentTextFieldValue,
    onValueChange = { newValue ->
      val textChanged = newValue.text != textFieldValueState.text
      textFieldValueState = newValue
      if (textChanged) {
        onValueChange(newValue.text)
      }
    },
    readOnly = readOnly,
  )
}

/**
 * Provides a floating Copy/Cut/Paste context menu for mouse input.
 *
 * Unlike touch input, Compose's built-in selection toolbar does not trigger on mouse gestures,
 * and right-click context menus are only supported on Samsung firmware.
 *
 * Shows the menu when text is selected (via drag or double-click) or on a primary button long-press.
 * Additionally, middle-clicking (wheel press) pastes directly from the clipboard.
 */
fun Modifier.textFieldContextMenu(
  contextMenu: TextFieldContextMenuController,
): Modifier = this
  .focusRequester(contextMenu.focusRequester)
  .onFocusChanged { focusState ->
    if (!focusState.isFocused) {
      contextMenu.hide()
    }
  }
  .onGloballyPositioned { coordinates ->
    contextMenu.bounds = coordinates.boundsInRoot()
  }
  .pointerInput(contextMenu) {
    awaitPointerEventScope {
      var primaryPressTimeMs = 0L
      var lastTertiaryPressTimeMs = 0L

      while (true) {
        val event = awaitPointerEvent(PointerEventPass.Initial)
        val change = event.changes.singleOrNull()?.takeIf { it.type == PointerType.Mouse } ?: continue

        when (event.type) {
          PointerEventType.Press -> {
            if (change.changedToDown()) {
              if (event.buttons.isPrimaryPressed) {
                primaryPressTimeMs = change.uptimeMillis
              }
              if (event.buttons.isTertiaryPressed) {
                // BasicTextField ignores tertiary (middle) clicks and does not move the cursor,
                // so consume the press immediately and paste at the current cursor/selection position
                change.consume()
                // Debounce tertiary clicks (300ms) to prevent duplicate pastes from worn/bouncing mouse switches
                if (change.uptimeMillis - lastTertiaryPressTimeMs >= 300L) {
                  lastTertiaryPressTimeMs = change.uptimeMillis
                  contextMenu.paste()
                }
              }
            }
          }

          PointerEventType.Release -> {
            if (change.changedToUp()) {
              val isLongPress = primaryPressTimeMs > 0L &&
                (change.uptimeMillis - primaryPressTimeMs) >= viewConfiguration.longPressTimeoutMillis
              primaryPressTimeMs = 0L // press outside followed by a release inside shouldn't trigger a long-press
              val hasSelection = !contextMenu.currentSelection.collapsed
              if (hasSelection || isLongPress) {
                contextMenu.show()
              }
            }
          }
        }

        // Do not consume pointer events here: rely on the underlying text field to place the cursor
        // and handle text selection (both drag and double-click) natively before Release.
      }
    }
  }
