package dev.eno2.openrgbremote.service

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.Service
import android.content.pm.ServiceInfo
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import dev.eno2.openrgbremote.R
import dev.eno2.openrgbremote.core.domain.model.EffectConfig
import dev.eno2.openrgbremote.core.domain.model.EffectState
import dev.eno2.openrgbremote.core.domain.testing.FakeEffectController
import dev.eno2.openrgbremote.core.effects.EffectId
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowLog
import org.robolectric.shadows.ShadowService
import org.robolectric.shadows.ShadowToast
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Android 14+ refuses the microphone type when the service is started from the background. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, shadows = [MicrophoneRefusingShadowService::class])
class EffectServiceTest {

    private val effects = FakeEffectController()
    private val context = ApplicationProvider.getApplicationContext<Application>()

    // Not create(): that would inject the real effect engine through Hilt.
    private val service = Robolectric.buildService(EffectService::class.java).get().also { it.effects = effects }
    private val shadow get() = shadowOf(service) as MicrophoneRefusingShadowService

    @Before
    fun grantMicrophone() = shadowOf(context).grantPermissions(Manifest.permission.RECORD_AUDIO)

    private fun warnings() = ShadowLog.getLogs().filter { it.tag == "EffectService" && it.type == Log.WARN }

    private fun assertRefusalHandled() {
        assertEquals(EffectState.Idle, effects.state.value)
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE, shadow.enteredTypes.last())
        assertTrue(shadow.isForegroundStopped)
        assertTrue(shadow.isStoppedBySelf)
        assertTrue(warnings().single().throwable is SecurityException)
        assertEquals(context.getString(R.string.effect_mic_refused), ShadowToast.getTextOfLatestToast())
    }

    @Test
    fun `a refused microphone service stops the music effect instead of crashing`() {
        effects.start(EffectConfig(EffectId.MUSIC))

        service.onStartCommand(null, 0, 1)

        assertRefusalHandled()
    }

    @Test
    fun `switching a running service to the music effect handles the refusal too`() {
        effects.start(EffectConfig(EffectId.RAINBOW_WAVE))
        service.onStartCommand(null, 0, 1)

        effects.start(EffectConfig(EffectId.MUSIC))

        assertRefusalHandled()
    }
}

@Implements(Service::class)
class MicrophoneRefusingShadowService : ShadowService() {
    /** Types of the successful startForeground calls. */
    val enteredTypes = mutableListOf<Int>()

    @Implementation
    override fun startForeground(id: Int, notification: Notification, foregroundServiceType: Int) {
        if (foregroundServiceType and ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE != 0) {
            throw SecurityException("Starting FGS with type microphone requires the app to be in the eligible state")
        }
        super.startForeground(id, notification, foregroundServiceType)
        enteredTypes += foregroundServiceType
    }
}
