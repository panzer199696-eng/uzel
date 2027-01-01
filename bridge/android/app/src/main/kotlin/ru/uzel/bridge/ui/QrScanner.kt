package ru.uzel.bridge.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import ru.uzel.bridge.ACCESS_LOCAL_NETWORK

/** Запрашиваем доступ до старта камеры. Один и тот же порядок при привязке и обновлении. */
@Composable
internal fun qrAction(
    prompt: String,
    denied: () -> Unit,
    read: (String) -> Unit,
): () -> Unit {
    val context = LocalContext.current
    val scanner = rememberLauncherForActivityResult(ScanContract()) { scan ->
        scan.contents?.let(read)
    }
    fun scan() {
        scanner.launch(ScanOptions().setDesiredBarcodeFormats(ScanOptions.QR_CODE)
            .setPrompt(prompt).setBeepEnabled(false).setOrientationLocked(false))
    }
    fun missing() = buildList {
        add(Manifest.permission.CAMERA)
        if (Build.VERSION.SDK_INT >= 37) add(ACCESS_LOCAL_NETWORK)
    }.filter { context.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }

    val request = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (missing().isEmpty()) scan() else denied()
    }
    return {
        val needed = missing()
        if (needed.isEmpty()) scan() else request.launch(needed.toTypedArray())
    }
}
