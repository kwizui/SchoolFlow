package app.schoolflow

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.schoolflow.data.SubjectCatalog
import app.schoolflow.ui.subjectArtwork
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SubjectArtworkTest {
    @Test fun allThematicIconsDrawDistinctVisibleVectorsAtSmallSizes() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val fingerprints = SubjectCatalog.builtIn.map { subject ->
            val drawable = requireNotNull(context.getDrawable(requireNotNull(subjectArtwork(subject.icon))))
            val bitmap = Bitmap.createBitmap(24, 24, Bitmap.Config.ARGB_8888)
            drawable.setBounds(0, 0, 24, 24)
            drawable.draw(Canvas(bitmap))
            val pixels = IntArray(24 * 24)
            bitmap.getPixels(pixels, 0, 24, 0, 0, 24, 24)
            bitmap.recycle()
            assertTrue(subject.name, pixels.count { it ushr 24 != 0 } >= 20)
            pixels.contentHashCode()
        }
        assertEquals(46, fingerprints.toSet().size)
    }
}
