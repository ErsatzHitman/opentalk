package com.opentalk.android.service

import android.content.pm.ServiceInfo

/**
 * The `foregroundServiceType` bits passed to `startForeground` (PLAN 7.5 / 12.3). `FOREGROUND_SERVICE_TYPE_SPECIAL_USE`
 * (bit 30) only exists from API 34, so older releases get no type for the plain bubble and only the microphone bit when
 * promoted: passing a bit the platform does not know risks an `IllegalArgumentException` against the manifest's types.
 * The manifest still declares `specialUse|microphone`; on API 29 to 33 the unknown bit is ignored when it is read.
 */
object ForegroundTypes {
    private const val API_SPECIAL_USE = 34

    @Suppress("InlinedApi")
    fun of(mic: Boolean, sdk: Int): Int = when {
        sdk >= API_SPECIAL_USE ->
            if (mic) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            else ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        mic -> ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        else -> 0 // FOREGROUND_SERVICE_TYPE_NONE: also a valid start from the background on API 30+ (no microphone type)
    }
}
