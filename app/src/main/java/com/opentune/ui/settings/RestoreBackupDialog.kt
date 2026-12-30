package com.opentune.ui.settings

import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import com.opentune.data.AppBackup
import com.opentune.i18n.Tr
import com.opentune.ui.components.FloatingDialog
import com.opentune.ui.components.SheetButton
import com.opentune.ui.components.SheetTone
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

/** Says which backup was opened, and what restoring it does, before anything is replaced. */
@Composable
internal fun RestoreBackupDialog(found: AppBackup.Found, onDismiss: () -> Unit, onRestore: () -> Unit) {
    val holds = Tr.f("Liked songs: {0}\nPlaylists: {1}\nPlays in your history: {2}", found.liked, found.playlists, found.plays)
    val made = found.day?.let { Tr.f("Made on {0}.", it.format(DateTimeFormatter.ofLocalizedDate(FormatStyle.LONG))) }
    FloatingDialog(
        onDismissRequest = onDismiss,
        title = { Text("Restore this backup?") },
        text = {
            Text(listOfNotNull(made, holds, Tr.t("This replaces the settings, history, likes and playlists on this phone now. It can't be undone.")).joinToString("\n\n"))
        },
        confirmButton = { SheetButton("Restore", tone = SheetTone.Danger, onClick = onRestore) },
        dismissButton = { SheetButton("Cancel", onClick = onDismiss, closes = true) },
    )
}
