package com.example.iaii.applications

data class InstalledApp(
    val packageName: String,
    val label: String,
    val normalizedLabel: String,
    val categoryHint: String,
    val isLaunchable: Boolean
)

data class AppMatchCandidate(
    val app: InstalledApp,
    val score: Int
)

sealed interface AppMatchResult {
    data class Exact(val app: InstalledApp) : AppMatchResult
    data class Ambiguous(val candidates: List<InstalledApp>) : AppMatchResult
    data object NotFound : AppMatchResult
}
