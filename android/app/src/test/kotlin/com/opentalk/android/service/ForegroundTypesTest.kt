package com.opentalk.android.service

import android.content.pm.ServiceInfo
import org.junit.Assert.assertEquals
import org.junit.Test

class ForegroundTypesTest {
    @Test
    fun api34AndUpUsesSpecialUseAndAddsTheMicrophone() {
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE, ForegroundTypes.of(mic = false, sdk = 34))
        assertEquals(
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
            ForegroundTypes.of(mic = true, sdk = 36),
        )
    }

    @Test
    fun api29To33NeverPassesTheSpecialUseBit() {
        for (sdk in 29..33) {
            assertEquals("plain bubble, sdk $sdk", 0, ForegroundTypes.of(mic = false, sdk = sdk))
            assertEquals("promoted, sdk $sdk", ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE, ForegroundTypes.of(mic = true, sdk = sdk))
        }
    }
}
