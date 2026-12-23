package com.amurcanov.tgwsproxy.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.*
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.amurcanov.tgwsproxy.R
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import android.os.Build
import androidx.core.content.edit
import androidx.compose.foundation.border
import androidx.compose.ui.platform.LocalContext

@Composable
internal fun AppearanceButton(onClick: () -> Unit) {
    IconButton(onClick = onClick) {
        Icon(painterResource(R.drawable.ic_palette), stringResource(R.string.theme))
    }
}

@Composable
internal fun AppearanceDialog(
    currentTheme: String,
    onThemeChange: (String) -> Unit,
    isDynamicColor: Boolean,
    onDynamicColorChange: (Boolean) -> Unit,
    currentPalette: String,
    onPaletteChange: (String) -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.theme)) },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(android.R.string.ok)) } },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                ThemeOption(
                    icon = R.drawable.ic_auto,
                    label = stringResource(R.string.theme_system),
                    selected = currentTheme == "system",
                    onClick = { onThemeChange("system"); onDismiss() }
                )
                ThemeOption(
                    icon = R.drawable.ic_light_mode,
                    label = stringResource(R.string.theme_light),
                    selected = currentTheme == "light",
                    onClick = { onThemeChange("light"); onDismiss() }
                )
                ThemeOption(
                    icon = R.drawable.ic_dark_mode,
                    label = stringResource(R.string.theme_dark),
                    selected = currentTheme == "dark",
                    onClick = { onThemeChange("dark"); onDismiss() }
                )

                HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp), color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

                val supportsDynamicColor = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
                val showDynamicColorOn = isDynamicColor && supportsDynamicColor
                val showPalettes = !showDynamicColorOn

                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        stringResource(R.string.dynamic_colors),
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.weight(1f),
                        color = if (supportsDynamicColor) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
                    )
                    Switch(
                        checked = showDynamicColorOn,
                        onCheckedChange = { onDynamicColorChange(it) },
                        enabled = supportsDynamicColor
                    )
                }

                AnimatedVisibility(visible = showPalettes) {
                    Column {
                        HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp), color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                        Text(
                            stringResource(R.string.palette),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(bottom = 6.dp, start = 4.dp)
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceEvenly
                        ) {
                            PaletteCircle("indigo", 0xFF5B588D, currentPalette, onPaletteChange)
                            PaletteCircle("forest", 0xFF5F5D68, currentPalette, onPaletteChange)
                            PaletteCircle("espresso", 0xFF6D4C41, currentPalette, onPaletteChange)
                        }
                        Spacer(modifier = Modifier.height(6.dp))
                    }
                }

                HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp), color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                val prefs = LocalContext.current.getSharedPreferences("lang_prefs", android.content.Context.MODE_PRIVATE)
                val currentLang = prefs.getString("app_language", "ru") ?: "ru"
                val activity = LocalContext.current as? android.app.Activity

                Text(
                    "Language / Язык",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = 6.dp, start = 4.dp)
                )
                ThemeOption(
                    label = "Русский",
                    selected = currentLang == "ru",
                    onClick = {
                        prefs.edit { putString("app_language", "ru") }
                        activity?.recreate()
                        onDismiss()
                    }
                )
                ThemeOption(
                    label = "English",
                    selected = currentLang == "en",
                    onClick = {
                        prefs.edit { putString("app_language", "en") }
                        activity?.recreate()
                        onDismiss()
                    }
                )
            }
        }
    )
}

@Composable
private fun ThemeOption(
    icon: Int? = null,
    label: String,
    selected: Boolean,
    onClick: () -> Unit
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(24.dp),
        color = if (selected) MaterialTheme.colorScheme.primaryContainer
        else MaterialTheme.colorScheme.surface,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            if (icon != null) {
                Icon(
                    painter = painterResource(id = icon),
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                    tint = if (selected) MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Text(
                text = label,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                color = if (selected) MaterialTheme.colorScheme.primary
                else MaterialTheme.colorScheme.onSurface,
                fontSize = 13.sp
            )
        }
    }
}
@Composable
private fun PaletteCircle(
    paletteId: String,
    colorHex: Long,
    selectedId: String,
    onClick: (String) -> Unit
) {
    val isSelected = paletteId == selectedId
    Box(
        modifier = Modifier
            .size(48.dp)
            .semantics { contentDescription = paletteId; selected = isSelected }
            .clip(CircleShape)
            .background(Color(colorHex))
            .clickable { onClick(paletteId) }
            .then(
                if (isSelected) Modifier.border(3.dp, MaterialTheme.colorScheme.primary, CircleShape)
                else Modifier
            )
    )
}
