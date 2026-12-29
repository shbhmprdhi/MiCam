package com.example.ui.navigation

import kotlinx.serialization.Serializable

@Serializable
object OnboardingRoute

@Serializable
object HomeRoute

@Serializable
object TimelineRoute

@Serializable
object BackupRoute

@Serializable
object LabsRoute

@Serializable
data class QuickView2KRoute(val cameraId: String, val fromControl: Boolean = false)

@Serializable
data class CameraControlRoute(val cameraId: String, val initialTab: Int = 0)
