package mx.sntss1puebla.credenciales

import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.view.View
import android.widget.ImageButton
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RadioHomeWidgetTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    @Test fun widgetIsRegisteredAsAResizableHomeScreenPlayer() {
        val provider = AppWidgetManager.getInstance(context).installedProviders.single {
            it.provider == ComponentName(context, RadioHomeWidget::class.java)
        }
        assertTrue(provider.widgetCategory and android.appwidget.AppWidgetProviderInfo.WIDGET_CATEGORY_HOME_SCREEN != 0)
        assertEquals(R.layout.widget_radio_home, provider.initialLayout)
        assertTrue(provider.resizeMode and android.appwidget.AppWidgetProviderInfo.RESIZE_HORIZONTAL != 0)
        assertEquals(0, provider.updatePeriodMillis)
    }

    @Test fun remoteViewsRenderAllControlsAndRespectFavoriteAndPlaybackState() = instrumentation.runOnMainSync {
        val snapshot = RadioHomeWidget.Snapshot("song:123", "Canción ficticia", "Artista ficticio",
            playing = true, previous = true, next = true, favorite = true)
        val view = RadioHomeWidget.views(context, snapshot).apply(context, null)
        assertEquals("Canción ficticia", view.findViewById<TextView>(R.id.widget_title).text.toString())
        assertEquals("Artista ficticio", view.findViewById<TextView>(R.id.widget_artist).text.toString())
        assertEquals(context.getString(R.string.radio_paused), view.findViewById<ImageButton>(R.id.widget_play).contentDescription)
        assertEquals(context.getString(R.string.radio_widget_favorited), view.findViewById<ImageButton>(R.id.widget_favorite).contentDescription)
        for (id in listOf(R.id.widget_unfavorite, R.id.widget_previous, R.id.widget_play, R.id.widget_next, R.id.widget_favorite)) {
            val button = view.findViewById<ImageButton>(id)
            assertNotNull(button.drawable)
            assertTrue(button.isEnabled)
            assertFalse(button.contentDescription.isNullOrBlank())
        }
        val density = context.resources.displayMetrics.density
        for (width in listOf(320, 400, 600)) {
            view.measure(View.MeasureSpec.makeMeasureSpec((width*density).toInt(), View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec((110*density).toInt(), View.MeasureSpec.EXACTLY))
            view.layout(0, 0, view.measuredWidth, view.measuredHeight)
            for (id in listOf(R.id.widget_unfavorite, R.id.widget_previous, R.id.widget_play, R.id.widget_next, R.id.widget_favorite))
                assertTrue(view.findViewById<ImageButton>(id).width >= 35 * density)
        }
        val empty = RadioHomeWidget.views(context, RadioHomeWidget.Snapshot()).apply(context, null)
        assertEquals(context.getString(R.string.app_name), empty.findViewById<TextView>(R.id.widget_title).text.toString())
        assertEquals(context.getString(R.string.play_radio_car), empty.findViewById<ImageButton>(R.id.widget_play).contentDescription)
        assertFalse(empty.findViewById<ImageButton>(R.id.widget_previous).isEnabled)
        assertFalse(empty.findViewById<ImageButton>(R.id.widget_favorite).isEnabled)
    }

    @Test fun likesAreIdempotentAndDoNotModifyOtherFavoritesOrListenCounts() {
        val song = "song:987654321"
        val initial = RadioPreferences.read(context)
        val listens = context.getSharedPreferences("radio_listens", android.content.Context.MODE_PRIVATE)
        val initialCounts = listens.all.toMap()
        try {
            RadioPreferences.save(context, initial.copy(songs = initial.songs - song))
            assertTrue(RadioPreferences.setSongFavorite(context, song, true))
            assertFalse(RadioPreferences.setSongFavorite(context, song, true))
            assertTrue(RadioPreferences.isFavorite(context, song))
            assertTrue(RadioPreferences.setSongFavorite(context, song, false))
            assertFalse(RadioPreferences.setSongFavorite(context, song, false))
            assertFalse(RadioPreferences.setSongFavorite(context, "commercial:1", true))
            assertEquals(initial.copy(songs = initial.songs - song), RadioPreferences.read(context))
            assertEquals(initialCounts, listens.all)
        } finally {
            RadioPreferences.save(context, initial)
        }
    }
}
