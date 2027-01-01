package tv.own.owntv.features.search

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import tv.own.owntv.ui.stage.StageButton
import tv.own.owntv.ui.theme.mpx

/**
 * Lightweight on-screen Arabic D-pad keyboard for Android TV search and text entry (Batch 1.7).
 *
 * Works completely independently of the device's system IME, keeping D-pad focus deterministic
 * across rows on Fire TV Stick / Android TV remotes.
 */
object ArabicKeyboardLayout {
    val rows: List<List<String>> = listOf(
        listOf("ض", "ص", "ث", "ق", "ف", "غ", "ع", "ه", "خ", "ح", "ج"),
        listOf("ش", "س", "ي", "ب", "ل", "ا", "ت", "ن", "م", "ك", "ط"),
        listOf("ئ", "ء", "ؤ", "ر", "لا", "ى", "ة", "و", "ز", "ظ", "د"),
        listOf("ذ", "أ", "إ", "آ", "1", "2", "3", "4", "5", "6", "7"),
        listOf("8", "9", "0"),
    )
}

@Composable
fun ArabicDpadKeyboard(
    value: String,
    onValueChange: (String) -> Unit,
    onSearch: () -> Unit,
    modifier: Modifier = Modifier,
) {
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
        Column(
            modifier = modifier.fillMaxWidth().padding(vertical = 8.mpx),
            verticalArrangement = Arrangement.spacedBy(8.mpx),
        ) {
            for (row in ArabicKeyboardLayout.rows) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.mpx),
                ) {
                    for (key in row) {
                        StageButton(
                            text = key,
                            onClick = { onValueChange(value + key) },
                            height = 46.mpx,
                            textSize = 20,
                        )
                    }
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.mpx),
            ) {
                StageButton(
                    text = androidx.compose.ui.res.stringResource(tv.own.owntv.R.string.arabic_kb_space),
                    onClick = { onValueChange("$value ") },
                    height = 46.mpx,
                    textSize = 18,
                )
                StageButton(
                    text = "⌫",
                    onClick = { if (value.isNotEmpty()) onValueChange(value.dropLast(1)) },
                    height = 46.mpx,
                    textSize = 20,
                )
                StageButton(
                    text = androidx.compose.ui.res.stringResource(tv.own.owntv.R.string.arabic_kb_clear),
                    onClick = { onValueChange("") },
                    height = 46.mpx,
                    textSize = 18,
                )
                StageButton(
                    text = androidx.compose.ui.res.stringResource(tv.own.owntv.R.string.arabic_kb_search),
                    onClick = onSearch,
                    height = 46.mpx,
                    textSize = 18,
                    tinted = true,
                )
            }
        }
    }
}
