package com.wifivpn.app.configuration

/**
 * Friendly names for excluded packages. [labelOf] returns null when the package
 * is not installed; the last segment of the package name is shown instead.
 */
internal object ExcludedAppLabels {

    fun resolve(packages: Set<String>, labelOf: (String) -> String?): List<String> {
        return packages.map { pkg ->
            labelOf(pkg) ?: pkg.substringAfterLast('.').replaceFirstChar { it.uppercase() }
        }.sortedBy { it.lowercase() }
    }
}
