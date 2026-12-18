package thysttv

import androidx.compose.material3.OutlinedTextField
import androidx.compose.runtime.*
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerEventType
import kotlin.test.*

@OptIn(ExperimentalComposeUiApi::class, InternalComposeUiApi::class)
class KeepTypingTest {
    @Test fun editingShortcutsStillWorkInTextFields() {
        var text by mutableStateOf("0:10:00")
        val scene = ImageComposeScene(320, 100)
        try {
            scene.setContent { OutlinedTextField(text, { text = it }, Modifier.keepTyping(), singleLine = true) }
            scene.render(0).close()
            for (type in listOf(PointerEventType.Press, PointerEventType.Release)) scene.sendPointerEvent(type, Offset(30f, 30f), button = PointerButton.Primary)
            scene.render(16_000_000).close()
            scene.sendKeyEvent(KeyEvent(Key.A, KeyEventType.KeyDown, isCtrlPressed = true))
            scene.render(32_000_000).close()
            scene.sendKeyEvent(KeyEvent(Key.Delete, KeyEventType.KeyDown))
            scene.render(48_000_000).close()
            assertEquals("", text)
        } finally { scene.close() }
    }
}
