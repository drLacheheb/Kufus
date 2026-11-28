package io.github.drlacheheb.kufus.domain.update

import androidx.compose.runtime.Immutable

@Immutable
data class AppVersion(
    val major: Int,
    val minor: Int,
    val patch: Int,
    val preRelease: List<String> = emptyList(),
) : Comparable<AppVersion> {
    val isPreRelease: Boolean
        get() = preRelease.isNotEmpty()

    val normalized: String
        get() =
            if (preRelease.isEmpty()) {
                "$major.$minor.$patch"
            } else {
                "$major.$minor.$patch-${preRelease.joinToString(".")}"
            }

    override fun compareTo(other: AppVersion): Int {
        val coreComparison =
            compareValuesBy(this, other, AppVersion::major, AppVersion::minor, AppVersion::patch)
        if (coreComparison != 0) return coreComparison

        return when {
            preRelease.isEmpty() && other.preRelease.isEmpty() -> 0
            preRelease.isEmpty() -> 1
            other.preRelease.isEmpty() -> -1
            else -> comparePreRelease(preRelease, other.preRelease)
        }
    }

    override fun toString(): String = normalized

    companion object {
        private val SEMVER_REGEX = Regex("""^[vV]?(\d+)\.(\d+)\.(\d+)(?:-([0-9A-Za-z.-]+))?(?:\+[0-9A-Za-z.-]+)?$""")

        fun parse(raw: String): AppVersion? {
            val match = SEMVER_REGEX.matchEntire(raw.trim()) ?: return null
            val major = match.groupValues[1].toIntOrNull() ?: return null
            val minor = match.groupValues[2].toIntOrNull() ?: return null
            val patch = match.groupValues[3].toIntOrNull() ?: return null
            val preRaw = match.groupValues[4]
            val preParts =
                if (preRaw.isEmpty()) {
                    emptyList()
                } else {
                    preRaw.split('.').also { parts ->
                        if (parts.any { it.isEmpty() }) return null
                    }
                }
            return AppVersion(major = major, minor = minor, patch = patch, preRelease = preParts)
        }

        private fun comparePreRelease(
            left: List<String>,
            right: List<String>,
        ): Int {
            val shared = minOf(left.size, right.size)
            for (index in 0 until shared) {
                val cmp = comparePreReleasePart(left[index], right[index])
                if (cmp != 0) return cmp
            }
            return left.size.compareTo(right.size)
        }

        private fun comparePreReleasePart(
            left: String,
            right: String,
        ): Int {
            val leftNum = left.toLongOrNull()
            val rightNum = right.toLongOrNull()
            return when {
                leftNum != null && rightNum != null -> leftNum.compareTo(rightNum)
                leftNum != null -> -1
                rightNum != null -> 1
                else -> left.compareTo(right, ignoreCase = true)
            }
        }
    }
}
