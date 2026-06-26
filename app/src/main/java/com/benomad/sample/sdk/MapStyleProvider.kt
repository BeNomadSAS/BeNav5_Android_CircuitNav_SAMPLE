package com.benomad.sample.sdk

import android.content.Context
import com.benomad.msdk.errormanager.Error
import com.benomad.msdk.errormanager.enumerations.ErrorType
import com.benomad.msdk.mapping.style.MapStyle
import com.benomad.msdk.mapping.style.MapStyleLoader
import com.benomad.msdk.mapping.style.POIStyle
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Loads and caches the bundled map style (a BeNomad graphic chart, `.cht`).
 *
 * A style is loaded once, app-wide, via [MapStyleLoader]. It must be loaded **after**
 * `Core.init` has run, because the chart + its PNG resources are deployed from
 * `assets/benomad_resources/` into the app's external files directory during init —
 * the chart sits at `<externalFilesDir>/day.cht` with the same directory as its base.
 *
 * The sample ships a single "Day" style to stay minimal; add a night chart the same way
 * if you want a dark style.
 */
class MapStyleProvider {

    /**
     * Loads the day style if not already loaded (idempotent). Returns `null` on success
     * or an [Error] if the chart could not be loaded (e.g. assets not deployed).
     * Runs file/native work off the main thread.
     */
    suspend fun load(appContext: Context): Error? = withContext(Dispatchers.IO) {
        if (MapStyleLoader.getStyle(STYLE_NAME) != null) return@withContext null
        // Surface a missing external dir as an Error (so the splash shows it) rather than
        // throwing an uncaught exception inside the coroutine.
        val baseDir = appContext.getExternalFilesDir(null) ?: return@withContext Error(
            ErrorType.CORE_RESOURCES,
            -1L,
            "External storage unavailable",
            "The external files directory is not available, so the map style cannot be loaded.",
        )
        val chartFile = File(baseDir, CHART_FILE)
        val loadError = MapStyleLoader.loadStyle(STYLE_NAME, chartFile, baseDir)
        if (loadError != null) return@withContext loadError
        // Register the destination marker style on the freshly loaded chart.
        registerLayerStyles(baseDir.path)
        null
    }

    /** The loaded style to hand to `MapView.setMapStyle(...)`, or null if not loaded yet. */
    fun style(): MapStyle? = MapStyleLoader.getStyle(STYLE_NAME)

    /**
     * Registers the destination-marker style on the loaded chart — used for the circuit
     * restart-position marker (drawn via [com.benomad.sample.map.DestinationMarkerManager]).
     *
     * `POIStyle.icon` must be an ABSOLUTE path to a PNG; the icon is deployed under
     * `<externalFilesDir>/img/` by Core.init. The `createPOIStyle` return is intentionally ignored:
     * the only non-null case is a duplicate registration for the same class ID, which is benign here.
     */
    private fun registerLayerStyles(baseDirPath: String) {
        // The style is always loaded by the time this runs (load() calls it only after a successful
        // loadStyle). Fail loudly if that invariant is ever broken, instead of silently skipping the
        // marker style (which would surface later as a missing icon).
        val style = checkNotNull(MapStyleLoader.getStyle(STYLE_NAME)) {
            "registerLayerStyles called before the style was loaded"
        }
        style.createPOIStyle(DESTINATION_CLASS_ID, POIStyle(icon = "$baseDirPath/img/routestop.png"))
    }

    companion object {
        /** Registry name of the day style. */
        const val STYLE_NAME = "Day"

        /** Chart file deployed by Core.init (from assets/benomad_resources/day.cht). */
        private const val CHART_FILE = "day.cht"

        /** Reserved class ID whose icon (route stop) exists in the stock chart; used for the
         *  circuit restart-position marker. */
        const val DESTINATION_CLASS_ID = 53101L
    }
}
