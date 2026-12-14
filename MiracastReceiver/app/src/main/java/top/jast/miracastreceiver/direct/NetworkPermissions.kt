package top.jast.miracastreceiver.direct

import android.Manifest.permission.*
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat

internal fun missingPermissions(context: Context, castPlus: Boolean): Array<String> =
    requiredPermissions(Build.VERSION.SDK_INT, castPlus) {
        ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
    }.toTypedArray()

/** The Huawei adapter also checks fine location on Android 13+. Request precise + coarse together. */
internal fun requiredPermissions(api: Int, castPlus: Boolean, granted: (String) -> Boolean) = buildList {
    if (api >= 33 && !granted(NEARBY_WIFI_DEVICES)) add(NEARBY_WIFI_DEVICES)
    if ((castPlus || api < 33) && !granted(ACCESS_FINE_LOCATION)) {
        add(ACCESS_COARSE_LOCATION)
        add(ACCESS_FINE_LOCATION)
    }
}
