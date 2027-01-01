package dev.armyja.cindylite.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.armyja.cindylite.R
import dev.armyja.cindylite.tr

@Composable
internal fun UnreadDot() {
    val label = tr(R.string.wb_unread)
    Spacer(Modifier.size(8.dp).background(Color(0xFF16AC65), CircleShape)
        .semantics { contentDescription = label })
}
