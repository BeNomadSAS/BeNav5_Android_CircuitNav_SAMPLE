package com.benomad.sample

/**
 * Centralised navigation route identifiers used by [AppNavHost].
 *
 * The onboarding routes are visited in order by [com.benomad.sample.onboarding.OnboardingRouter]
 * (consent → license → permissions → splash) before reaching the app content. The map is the home
 * screen; the circuit guidance screen is reached from it.
 */
object AppRoutes {
    /** One-time license/terms consent. */
    const val CONSENT = "consent"

    /** License (purchase UUID) entry. */
    const val LICENSE = "license"

    /** Runtime location permission request. */
    const val LOCATION_PERMISSION = "location_permission"

    /** Runtime notification permission request (Android 13+ only). */
    const val NOTIFICATION_PERMISSION = "notification_permission"

    /** SDK initialization + map data download progress. */
    const val SPLASH = "splash"

    /** The interactive map — the app's home screen, from which a circuit is launched. */
    const val MAP = "map"

    /** Active circuit guidance. */
    const val GUIDANCE = "guidance"
}
