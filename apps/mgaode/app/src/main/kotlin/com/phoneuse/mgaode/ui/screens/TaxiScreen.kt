package com.phoneuse.mgaode.ui.screens

import androidx.compose.runtime.Composable
import androidx.navigation.NavController

/** Taxi uses the location/route flow and hands off a real ride request to the provider. */
@Composable
fun TaxiScreen(navController: NavController) {
    RoutePlanningScreen(navController, initialMode = "打车")
}
