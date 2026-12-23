package mx.sntss1puebla.credenciales

import android.Manifest
import android.os.Build
import android.view.View
import androidx.test.platform.app.InstrumentationRegistry
import android.widget.ImageButton
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RadioCompactPlayerTest {
    @Test fun compactHidesOnlyDetailsKeepsControlsAndSurvivesRecreation() {
        val details = listOf(R.id.radio_artwork, R.id.radio_cache_status, R.id.song_lyrics_heading, R.id.lyrics_scroll)
        val controls = listOf(
            R.id.previous_song, R.id.play_native_radio, R.id.next_song, R.id.song_seek,
            R.id.radio_secondary_controls, R.id.quality_spinner,
        )
        // Keep the runtime permission dialog from pausing this layout/recreation test.
        // This runs only in the instrumented Android test process.
        if (Build.VERSION.SDK_INT >= 33) {
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            instrumentation.uiAutomation.grantRuntimePermission(
                instrumentation.targetContext.packageName, Manifest.permission.POST_NOTIFICATIONS)
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val toggle = activity.findViewById<ImageButton>(R.id.toggle_radio_details)
                assertEquals(activity.getString(R.string.radio_collapse_details), toggle.contentDescription.toString())
                assertTrue(toggle.performClick())
                details.forEach { assertEquals(View.GONE, activity.findViewById<View>(it).visibility) }
                controls.forEach { assertTrue(activity.findViewById<View>(it).isShown) }
                assertEquals(activity.getString(R.string.radio_expand_details), toggle.contentDescription.toString())
            }
            scenario.recreate()
            scenario.onActivity { activity ->
                val toggle = activity.findViewById<ImageButton>(R.id.toggle_radio_details)
                details.forEach { assertEquals(View.GONE, activity.findViewById<View>(it).visibility) }
                assertTrue(toggle.performClick())
                details.forEach { assertEquals(View.VISIBLE, activity.findViewById<View>(it).visibility) }
                controls.forEach { assertTrue(activity.findViewById<View>(it).isShown) }
                assertEquals(activity.getString(R.string.radio_collapse_details), toggle.contentDescription.toString())
            }
        }
    }
}
