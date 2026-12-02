package com.onyx.browser.ui.settings

import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Accessibility
import androidx.compose.material.icons.filled.Code
import androidx.compose.material.icons.filled.Devices
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Palette
import androidx.compose.material.icons.filled.PlayCircle
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import com.onyx.browser.data.preferences.BrowserPreferences
import com.onyx.browser.ui.components.AppTopBar
import com.onyx.browser.ui.components.CardContainer
import com.onyx.browser.ui.components.ExpressiveSectionHeader
import com.onyx.browser.ui.components.PreferenceItem
import com.onyx.browser.ui.theme.AccentColorManager
import com.onyx.browser.ui.theme.OnyxTheme
import com.onyx.browser.update.AppUpdateManager

class SettingsActivity : AppCompatActivity() {

    private lateinit var preferences: BrowserPreferences

    private var hasUpdateBadge by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        AccentColorManager.applyThemeOverlay(this)
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)

        preferences = BrowserPreferences.getInstance(this)
        loadState()

        setContent {
            val isDark = when (preferences.themeMode) {
                BrowserPreferences.THEME_DARK -> true
                BrowserPreferences.THEME_LIGHT -> false
                else -> isSystemInDarkTheme()
            }

            OnyxTheme(darkTheme = isDark, isAmoled = false) {
                SettingsScreen(
                    onBackClick = { finish() },
                    onSearchEngineClick = { SettingsNavigator.navigate(this, SettingsDestination.SEARCH_ENGINE) },
                    onAppearanceClick = { SettingsNavigator.navigate(this, SettingsDestination.APPEARANCE) },
                    onAutofillClick = { SettingsNavigator.navigate(this, SettingsDestination.AUTOFILL) },
                    onVideoOptionsClick = { SettingsNavigator.navigate(this, SettingsDestination.VIDEO_PLAYBACK) },
                    onDownloadSettingsClick = { SettingsNavigator.navigate(this, SettingsDestination.DOWNLOADS) },
                    onAccessibilityClick = { SettingsNavigator.navigate(this, SettingsDestination.ACCESSIBILITY) },
                    onShieldsClick = { SettingsNavigator.navigate(this, SettingsDestination.SHIELDS) },
                    onUserAgentClick = {
                        UserAgentPickerBottomSheet {}.show(supportFragmentManager, UserAgentPickerBottomSheet.TAG)
                    },
                    onSitePermissionsClick = { SettingsNavigator.navigate(this, SettingsDestination.SITE_SETTINGS) },
                    onUserScriptsClick = { SettingsNavigator.navigate(this, SettingsDestination.USER_SCRIPTS) },
                    hasUpdateBadge = hasUpdateBadge,
                    onAboutClick = { SettingsNavigator.navigate(this, SettingsDestination.ABOUT) }
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        loadState()
    }

    private fun loadState() {
        hasUpdateBadge = AppUpdateManager.getCachedUpdate(this) != null
    }
}

@Composable
fun SettingsScreen(
    onBackClick: () -> Unit,
    onSearchEngineClick: () -> Unit,
    onAppearanceClick: () -> Unit,
    onAutofillClick: () -> Unit,
    onVideoOptionsClick: () -> Unit,
    onDownloadSettingsClick: () -> Unit,
    onAccessibilityClick: () -> Unit,
    onShieldsClick: () -> Unit,
    onUserAgentClick: () -> Unit,
    onSitePermissionsClick: () -> Unit,
    onUserScriptsClick: () -> Unit,
    hasUpdateBadge: Boolean,
    onAboutClick: () -> Unit
) {
    val scrollState = rememberScrollState()

    Scaffold(
        topBar = {
            AppTopBar(
                title = "Settings",
                onBackClick = onBackClick
            )
        },
        containerColor = MaterialTheme.colorScheme.background
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(scrollState)
                .padding(bottom = 32.dp)
        ) {
            ExpressiveSectionHeader(
                title = "General",
                icon = Icons.Default.Tune
            )
            CardContainer {
                PreferenceItem(
                    title = "Search Engine",
                    icon = Icons.Default.Search,
                    modifier = Modifier.testTag("settings_search_engine"),
                    onClick = onSearchEngineClick
                )

                PreferenceItem(
                    title = "Appearance & Theme",
                    icon = Icons.Default.Palette,
                    modifier = Modifier.testTag("settings_appearance"),
                    onClick = onAppearanceClick
                )

                PreferenceItem(
                    title = "Autofill & Passwords",
                    icon = Icons.Default.Lock,
                    modifier = Modifier.testTag("settings_autofill"),
                    onClick = onAutofillClick
                )

                PreferenceItem(
                    title = "Video & Media Playback",
                    icon = Icons.Default.PlayCircle,
                    modifier = Modifier.testTag("settings_video_playback"),
                    onClick = onVideoOptionsClick
                )

                PreferenceItem(
                    title = "Downloads Settings",
                    icon = Icons.Default.Download,
                    modifier = Modifier.testTag("settings_downloads"),
                    onClick = onDownloadSettingsClick
                )

                PreferenceItem(
                    title = "Accessibility & Gestures",
                    icon = Icons.Default.Accessibility,
                    modifier = Modifier.testTag("settings_accessibility"),
                    onClick = onAccessibilityClick
                )
            }

            ExpressiveSectionHeader(
                title = "Privacy & Security",
                icon = Icons.Default.Shield
            )
            CardContainer {
                PreferenceItem(
                    title = "Shields & Privacy",
                    icon = Icons.Default.Shield,
                    modifier = Modifier.testTag("settings_shields"),
                    onClick = onShieldsClick
                )

                PreferenceItem(
                    title = "User-Agent Client",
                    icon = Icons.Default.Devices,
                    modifier = Modifier.testTag("settings_user_agent"),
                    onClick = onUserAgentClick
                )

                PreferenceItem(
                    title = "Site Permissions",
                    icon = Icons.Default.Security,
                    modifier = Modifier.testTag("settings_site_permissions"),
                    onClick = onSitePermissionsClick
                )

                PreferenceItem(
                    title = "User Scripts",
                    icon = Icons.Default.Code,
                    modifier = Modifier.testTag("settings_user_scripts"),
                    onClick = onUserScriptsClick
                )
            }

            ExpressiveSectionHeader(
                title = "About",
                icon = Icons.Default.Info
            )
            CardContainer {
                PreferenceItem(
                    title = "About Manta Browser",
                    icon = Icons.Default.Info,
                    modifier = Modifier.testTag("settings_about"),
                    trailingContent = if (hasUpdateBadge) {
                        {
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(MaterialTheme.colorScheme.primary)
                                    .padding(horizontal = 10.dp, vertical = 4.dp)
                            ) {
                                Text(
                                    text = "Update",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onPrimary,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                        }
                    } else null,
                    onClick = onAboutClick
                )
            }
        }
    }
}
