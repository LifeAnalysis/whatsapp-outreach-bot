package com.whatsapp.sender.ui.navigation

import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.automirrored.filled.Message
import androidx.compose.material.icons.filled.Dashboard
import androidx.compose.material.icons.filled.HealthAndSafety
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.navigation.NavDestination.Companion.hierarchy
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.whatsapp.sender.ui.screens.DashboardScreen
import com.whatsapp.sender.ui.screens.DiagnosticsScreen
import com.whatsapp.sender.ui.screens.LogsScreen
import com.whatsapp.sender.ui.screens.RecipientsScreen
import com.whatsapp.sender.ui.screens.SettingsScreen
import com.whatsapp.sender.ui.screens.VariationsScreen

enum class Tab(val route: String, val label: String, val icon: ImageVector) {
    Dashboard("dashboard", "Home", Icons.Filled.Dashboard),
    Diagnostics("diagnostics", "Diag", Icons.Filled.HealthAndSafety),
    Logs("logs", "Logs", Icons.AutoMirrored.Filled.List),
    Recipients("recipients", "Leads", Icons.Filled.Person),
    Variations("variations", "Msgs", Icons.AutoMirrored.Filled.Message),
    Settings("settings", "Settings", Icons.Filled.Settings),
}

@Composable
fun MainNav(
    isAccessibilityEnabled: Boolean,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onForceStart: () -> Unit,
    onOpenAccessibilitySettings: () -> Unit,
    onRequestNotificationPermission: () -> Unit,
    onRequestIgnoreBattery: () -> Unit,
    onReRunSetup: () -> Unit,
    onTestConnection: () -> Unit,
) {
    val navController = rememberNavController()

    Scaffold(
        bottomBar = {
            NavigationBar {
                val backStackEntry by navController.currentBackStackEntryAsState()
                val currentRoute = backStackEntry?.destination?.route
                Tab.values().forEach { tab ->
                    NavigationBarItem(
                        selected = currentRoute?.let { route ->
                            backStackEntry?.destination?.hierarchy?.any { it.route == tab.route } == true
                        } == true,
                        onClick = {
                            navController.navigate(tab.route) {
                                popUpTo(navController.graph.findStartDestination().id) { saveState = true }
                                launchSingleTop = true
                                restoreState = true
                            }
                        },
                        label = { Text(tab.label) },
                        icon = { Icon(tab.icon, contentDescription = tab.label) },
                    )
                }
            }
        },
    ) { padding ->
        NavHost(
            navController = navController,
            startDestination = Tab.Dashboard.route,
            modifier = Modifier.padding(padding),
        ) {
            composable(Tab.Dashboard.route) {
                DashboardScreen(
                    isAccessibilityEnabled = isAccessibilityEnabled,
                    onStart = onStart,
                    onStop = onStop,
                    onForceStart = onForceStart,
                    onOpenAccessibilitySettings = onOpenAccessibilitySettings,
                )
            }
            composable(Tab.Diagnostics.route) { DiagnosticsScreen() }
            composable(Tab.Logs.route) { LogsScreen() }
            composable(Tab.Recipients.route) { RecipientsScreen() }
            composable(Tab.Variations.route) { VariationsScreen() }
            composable(Tab.Settings.route) {
                SettingsScreen(
                    onEnableAccessibility = onOpenAccessibilitySettings,
                    onRequestNotificationPermission = onRequestNotificationPermission,
                    onReRunSetup = onReRunSetup,
                    onTestConnection = onTestConnection,
                    onRequestIgnoreBattery = onRequestIgnoreBattery,
                )
            }
        }
    }
}
