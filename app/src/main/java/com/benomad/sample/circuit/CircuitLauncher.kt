package com.benomad.sample.circuit

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.benomad.msdk.core.Core
import com.benomad.sample.R
import com.benomad.sample.sdk.SdkConfig
import com.benomad.sample.sdk.SdkProvider
import com.benomad.sample.ui.theme.SampleCardElevation
import com.benomad.sample.ui.theme.SampleCardShape
import kotlinx.coroutines.launch

/**
 * The CircuitNav entry point on the map: a small panel that lets the user **choose a circuit source**
 * and then **Start circuit**.
 *
 * The source is either a bundled example under `assets/circuits/` (listed via
 * [CircuitCommandRepository.listBundled]) or a JSON document the user picks from device storage with
 * the system file picker — Storage Access Framework, so **no storage permission** is needed and it
 * works with scoped storage. Start builds the chosen source ([CircuitController.build]) showing a
 * spinner, then calls [onLaunch] (navigate to guidance) on success or toasts the failure.
 *
 * It renders **nothing** unless the feature is enabled ([SdkConfig.CIRCUIT_NAV_ENABLED]) AND the
 * active license carries the circuit option ([SdkConfig.CIRCUIT_LICENSE_OPTION]), so the whole
 * feature self-disables cleanly when the license doesn't allow it.
 *
 * @param onLaunch invoked after a successful build (navigate to the guidance screen, which starts
 *   the armed circuit).
 */
@Composable
fun CircuitLauncher(sdk: SdkProvider, onLaunch: () -> Unit, modifier: Modifier = Modifier) {
    if (!isCircuitNavAvailable()) return
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    // Bundled examples are fixed for the session; a picked document is selected on top of them.
    val bundled = remember { sdk.circuitCommandRepository.listBundled() }
    var selected by remember { mutableStateOf<CircuitSource?>(bundled.firstOrNull()) }
    var menuOpen by remember { mutableStateOf(false) }
    var building by remember { mutableStateOf(false) }

    // System file picker (Storage Access Framework): MIME application/json → a content:// URI we can
    // read with no storage permission. Persist read access (best-effort) so it survives app restarts.
    val openDocument = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            runCatching {
                context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            selected = CircuitSource.Document(
                uri = uri,
                label = documentDisplayName(context, uri) ?: context.getString(R.string.circuit_source_picked),
            )
        }
    }

    // Build the selected source off the tap; the coroutine is tied to this composition.
    val start: () -> Unit = start@{
        val source = selected ?: return@start
        if (building) return@start
        building = true
        scope.launch {
            try {
                when (val result = sdk.circuitController.build(source)) {
                    is CircuitController.BuildResult.Success -> onLaunch()
                    is CircuitController.BuildResult.Failure ->
                        Toast.makeText(context, result.message, Toast.LENGTH_LONG).show()
                }
            } finally {
                // Always clear the spinner, even if the composition scope is cancelled mid-build.
                building = false
            }
        }
    }

    Surface(
        modifier = modifier,
        shape = SampleCardShape,
        tonalElevation = 3.dp,
        shadowElevation = SampleCardElevation,
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Text(stringResource(R.string.circuit_source_label), style = MaterialTheme.typography.labelMedium)
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // Source selector: the bundled examples, then "Load from device…" (the file picker).
                Box(modifier = Modifier.weight(1f)) {
                    OutlinedButton(onClick = { menuOpen = true }, modifier = Modifier.fillMaxWidth()) {
                        Text(
                            text = selected?.label ?: stringResource(R.string.circuit_source_none),
                            modifier = Modifier.weight(1f),
                        )
                        Icon(Icons.Filled.ArrowDropDown, contentDescription = null)
                    }
                    DropdownMenu(
                        expanded = menuOpen,
                        onDismissRequest = { menuOpen = false },
                        // The menu's default background is the theme's surfaceContainer, which is a teal
                        // brand accent here — force a plain surface (white in the light theme) with no
                        // tonal tint, rounded + softly shadowed to match the sample's other cards.
                        shape = SampleCardShape,
                        containerColor = MaterialTheme.colorScheme.surface,
                        tonalElevation = 0.dp,
                        shadowElevation = SampleCardElevation,
                    ) {
                        bundled.forEach { src ->
                            DropdownMenuItem(
                                text = { Text(src.label) },
                                onClick = {
                                    selected = src
                                    menuOpen = false
                                },
                            )
                        }
                        if (bundled.isNotEmpty()) HorizontalDivider()
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.circuit_source_browse)) },
                            onClick = {
                                menuOpen = false
                                openDocument.launch(arrayOf("application/json"))
                            },
                        )
                    }
                }
                Button(onClick = start, enabled = !building && selected != null) {
                    if (building) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                            color = LocalContentColor.current,
                        )
                    } else {
                        Text(stringResource(R.string.circuit_start))
                    }
                }
            }
        }
    }
}

/** The display name of a picked document (from `OpenableColumns`), without the `.json` suffix. */
private fun documentDisplayName(context: Context, uri: Uri): String? =
    context.contentResolver
        .query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
        ?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0)?.removeSuffix(".json") else null }

/**
 * True when the CircuitNav feature is enabled and the current license allows circuit navigation.
 * The license option is read from `Core.getInstance().licenseInfo`, populated by `Core.init` —
 * already completed by the time the map screen (this panel's only caller) is shown.
 */
private fun isCircuitNavAvailable(): Boolean =
    SdkConfig.CIRCUIT_NAV_ENABLED &&
        Core.getInstance().licenseInfo?.getLicOption(SdkConfig.CIRCUIT_LICENSE_OPTION) != null
