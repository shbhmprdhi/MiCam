package com.example.core.updater

/**
 * Pure Kotlin semantic version parser & comparator supporting `major.minor.patch`
 * (and date-based `YYYY.MM.DD`) with optional `-beta.N` prerelease suffixes.
 */
data class Semver(
    val major: Int,
    val minor: Int,
    val patch: Int,
    val betaNumber: Int? = null
) : Comparable<Semver> {

    val isPrerelease: Boolean get() = betaNumber != null

    override fun compareTo(other: Semver): Int {
        major.compareTo(other.major).takeIf { it != 0 }?.let { return it }
        minor.compareTo(other.minor).takeIf { it != 0 }?.let { return it }
        patch.compareTo(other.patch).takeIf { it != 0 }?.let { return it }
        return when {
            this.betaNumber == null && other.betaNumber == null -> 0
            this.betaNumber == null && other.betaNumber != null -> 1   // stable > beta of same core
            this.betaNumber != null && other.betaNumber == null -> -1  // beta < stable of same core
            else -> this.betaNumber!!.compareTo(other.betaNumber!!)
        }
    }

    override fun toString(): String = buildString {
        append("$major.$minor.$patch")
        if (betaNumber != null) append("-beta.$betaNumber")
    }

    companion object {
        private val SEMVER_REGEX = Regex("^v?(\\d+)\\.(\\d+)(?:\\.(\\d+))?(?:-beta\\.(\\d+))?$", RegexOption.IGNORE_CASE)

        fun parseOrNull(raw: String?): Semver? {
            val trimmed = raw?.trim().orEmpty()
            val match = SEMVER_REGEX.matchEntire(trimmed) ?: return null
            val major = match.groupValues[1].toIntOrNull() ?: return null
            val minor = match.groupValues[2].toIntOrNull() ?: return null
            val patch = match.groupValues[3].takeIf { it.isNotEmpty() }?.toIntOrNull() ?: 0
            val beta = match.groupValues[4].takeIf { it.isNotEmpty() }?.toIntOrNull()
            return Semver(major = major, minor = minor, patch = patch, betaNumber = beta)
        }

        /**
         * Returns true when switching from a newer installed Beta build to an older Stable build
         * must be blocked to prevent an accidental downgrade.
         */
        fun isDowngradeBlocked(
            currentVersionCode: Long,
            currentVersionName: String,
            targetVersionCode: Long,
            targetVersionName: String,
            targetChannel: UpdateChannel
        ): Boolean {
            if (targetChannel != UpdateChannel.STABLE) return false
            if (targetVersionCode < currentVersionCode) return true
            if (targetVersionCode == currentVersionCode) {
                val cur = parseOrNull(currentVersionName)
                val tgt = parseOrNull(targetVersionName)
                if (cur != null && tgt != null && tgt < cur) return true
            }
            return false
        }
    }
}
