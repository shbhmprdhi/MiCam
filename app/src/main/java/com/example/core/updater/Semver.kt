package com.example.core.updater

/**
 * Pure Kotlin semantic version parser & comparator supporting `major.minor.patch`
 * (and optional `v` prefix or prerelease suffix) for fallback update checks.
 */
data class Semver(
    val major: Int,
    val minor: Int,
    val patch: Int,
    val prerelease: String? = null
) : Comparable<Semver> {

    val isPrerelease: Boolean get() = !prerelease.isNullOrBlank()

    override fun compareTo(other: Semver): Int {
        major.compareTo(other.major).takeIf { it != 0 }?.let { return it }
        minor.compareTo(other.minor).takeIf { it != 0 }?.let { return it }
        patch.compareTo(other.patch).takeIf { it != 0 }?.let { return it }
        return when {
            this.prerelease == null && other.prerelease == null -> 0
            this.prerelease == null && other.prerelease != null -> 1
            this.prerelease != null && other.prerelease == null -> -1
            else -> comparePrerelease(this.prerelease!!, other.prerelease!!)
        }
    }

    override fun toString(): String = buildString {
        append("$major.$minor.$patch")
        if (!prerelease.isNullOrBlank()) append("-$prerelease")
    }

    companion object {
        private val SEMVER_REGEX = Regex(
            "^v?(\\d+)\\.(\\d+)(?:\\.(\\d+))?(?:-([0-9A-Za-z.-]+))?$",
            RegexOption.IGNORE_CASE
        )

        fun parseOrNull(raw: String?): Semver? {
            val trimmed = raw?.trim().orEmpty()
            val match = SEMVER_REGEX.matchEntire(trimmed) ?: return null
            val major = match.groupValues[1].toIntOrNull() ?: return null
            val minor = match.groupValues[2].toIntOrNull() ?: return null
            val patch = match.groupValues[3].takeIf { it.isNotEmpty() }?.toIntOrNull() ?: 0
            val pre = match.groupValues[4].takeIf { it.isNotEmpty() }
            return Semver(major = major, minor = minor, patch = patch, prerelease = pre)
        }

        private fun comparePrerelease(a: String, b: String): Int {
            val partsA = a.split('.')
            val partsB = b.split('.')
            val count = maxOf(partsA.size, partsB.size)
            for (i in 0 until count) {
                val pa = partsA.getOrNull(i) ?: return -1
                val pb = partsB.getOrNull(i) ?: return 1
                val na = pa.toIntOrNull()
                val nb = pb.toIntOrNull()
                val cmp = if (na != null && nb != null) na.compareTo(nb) else pa.compareTo(pb, ignoreCase = true)
                if (cmp != 0) return cmp
            }
            return 0
        }
    }
}
