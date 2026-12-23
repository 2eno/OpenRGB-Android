package dev.eno2.openrgbremote

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import dev.eno2.openrgbremote.core.data.connection.ConnectionKeepAlive
import dev.eno2.openrgbremote.core.domain.model.QuickAction
import dev.eno2.openrgbremote.core.domain.repository.EffectLauncher
import dev.eno2.openrgbremote.core.domain.testing.FakeConnectionRepository
import dev.eno2.openrgbremote.core.domain.testing.FakeEffectController
import dev.eno2.openrgbremote.core.domain.testing.FakeLightingRepository
import dev.eno2.openrgbremote.core.domain.testing.FakeProfileRepository
import dev.eno2.openrgbremote.core.domain.testing.FakeServerRepository
import dev.eno2.openrgbremote.core.domain.usecase.ApplyProfile
import dev.eno2.openrgbremote.core.domain.usecase.GetProfile
import dev.eno2.openrgbremote.core.domain.usecase.ObserveServerOverviews
import dev.eno2.openrgbremote.quick.QuickActionRunner
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import java.io.Closeable
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/** MainActivity is exported as the launcher: only the app itself may make it run an action. */
@RunWith(RobolectricTestRunner::class)
class MainActivityRunActionTest {

    private val context = ApplicationProvider.getApplicationContext<Application>()

    /** Every run of an action starts by acquiring a keep-alive. */
    private var runs = 0

    private val connections = FakeConnectionRepository()
    private val effects = FakeEffectController()
    private val launcher = object : EffectLauncher {
        override fun start(config: dev.eno2.openrgbremote.core.domain.model.EffectConfig) = effects.start(config)
        override fun stop() = effects.stop()
    }
    private val runner = QuickActionRunner(
        connections,
        ConnectionKeepAlive { runs++; Closeable {} },
        GetProfile(FakeProfileRepository(emptyList())),
        ApplyProfile(ObserveServerOverviews(FakeServerRepository(emptyList()), connections), FakeLightingRepository(), launcher),
        effects,
        launcher,
    )

    private fun launch(intent: Intent): ActivityController<MainActivity> {
        val controller = Robolectric.buildActivity(MainActivity::class.java, intent)
        // Runs after Hilt's own listener, so this replaces the injected runner.
        controller.get().let { activity -> activity.addOnContextAvailableListener { activity.runner = runner } }
        controller.setup()
        idle()
        return controller
    }

    private fun idle() = shadowOf(context.mainLooper).idle()

    private fun foreignIntent() = Intent(context, MainActivity::class.java).putExtra("run_action", "off")

    private fun launcherIntent() = Intent(context, MainActivity::class.java)

    @Test
    fun `an intent to the exported activity does not run the action`() {
        launch(foreignIntent())

        assertEquals(0, runs)
    }

    @Test
    fun `a new intent to the exported activity does not run the action`() {
        val controller = launch(launcherIntent())

        controller.newIntent(foreignIntent())
        idle()

        assertEquals(0, runs)
    }

    @Test
    fun `the app's run intent runs the action on a cold start`() {
        launch(MainActivity.runIntent(context, QuickAction.Off))

        assertEquals(1, runs)
    }

    @Test
    fun `the app's run intent runs the action on a running activity`() {
        val controller = launch(launcherIntent())

        controller.newIntent(MainActivity.runIntent(context, QuickAction.Off))
        idle()

        assertEquals(1, runs)
    }

    @Test
    fun `the run intent addresses a non-exported alias of the activity`() {
        val component: ComponentName = MainActivity.runIntent(context, QuickAction.Off).component!!

        val info = context.packageManager.getActivityInfo(component, 0)

        assertEquals(MainActivity::class.java.name, info.targetActivity)
        assertFalse(info.exported)
    }
}
