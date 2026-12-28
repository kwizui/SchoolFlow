package app.schoolflow.debug.widgets

import android.widget.FrameLayout
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import app.schoolflow.widget.WidgetKind
import kotlin.math.roundToInt

@Composable
private fun WidgetRemotePreview(
    kind: WidgetKind,
    variant: DesignVariant,
    scenario: FixtureScenario = FixtureScenario.ACTIVE,
    surface: SurfaceMode = SurfaceMode.AMOLED
) {
    val ctx = LocalContext.current
    val density = LocalDensity.current
    val (wDp, hDp) = WidgetGalleryActivity.defaultSize(kind)
    val snap = WidgetPreviewFixtures.snapshot(scenario)
    Box(
        modifier = Modifier
            .background(if (surface == SurfaceMode.TRANS_LIGHT) Color(0xFFDCE3EC) else Color(0xFF14161B))
            .padding(16.dp),
        contentAlignment = Alignment.Center
    ) {
        AndroidView(
            factory = { FrameLayout(ctx) },
            update = { host ->
                host.removeAllViews()
                val rv = WidgetVariantRenderers(ctx).render(kind, variant, snap, wDp, hDp, surface)
                host.addView(
                    rv.apply(ctx, host),
                    FrameLayout.LayoutParams(
                        with(density) { wDp.dp.toPx().roundToInt() },
                        with(density) { hDp.dp.toPx().roundToInt() }
                    )
                )
            },
            modifier = Modifier.size(wDp.dp, hDp.dp)
        )
    }
}

@Preview(name = "DAY - A Editorial", showBackground = true, backgroundColor = 0xFF14161B)
@Composable
private fun DayVariantAPreview() = WidgetRemotePreview(WidgetKind.DAY, DesignVariant.A)

@Preview(name = "DAY - B Pixel Split", showBackground = true, backgroundColor = 0xFF14161B)
@Composable
private fun DayVariantBPreview() = WidgetRemotePreview(WidgetKind.DAY, DesignVariant.B)

@Preview(name = "DAY - C Hairline Ledger", showBackground = true, backgroundColor = 0xFF14161B)
@Composable
private fun DayVariantCPreview() = WidgetRemotePreview(WidgetKind.DAY, DesignVariant.C)

@Preview(name = "WIDE - A Editorial", showBackground = true, backgroundColor = 0xFF14161B)
@Composable
private fun WideVariantAPreview() = WidgetRemotePreview(WidgetKind.WIDE, DesignVariant.A)

@Preview(name = "WIDE - B Pixel Split", showBackground = true, backgroundColor = 0xFF14161B)
@Composable
private fun WideVariantBPreview() = WidgetRemotePreview(WidgetKind.WIDE, DesignVariant.B)

@Preview(name = "WIDE - C Hairline Ledger", showBackground = true, backgroundColor = 0xFF14161B)
@Composable
private fun WideVariantCPreview() = WidgetRemotePreview(WidgetKind.WIDE, DesignVariant.C)

@Preview(name = "SMALL - A Editorial", showBackground = true, backgroundColor = 0xFF14161B)
@Composable
private fun SmallVariantAPreview() = WidgetRemotePreview(WidgetKind.SMALL, DesignVariant.A)

@Preview(name = "SMALL - B Pixel Split", showBackground = true, backgroundColor = 0xFF14161B)
@Composable
private fun SmallVariantBPreview() = WidgetRemotePreview(WidgetKind.SMALL, DesignVariant.B)

@Preview(name = "SMALL - C Hairline Ledger", showBackground = true, backgroundColor = 0xFF14161B)
@Composable
private fun SmallVariantCPreview() = WidgetRemotePreview(WidgetKind.SMALL, DesignVariant.C)

@Preview(name = "STRIP - A Editorial", showBackground = true, backgroundColor = 0xFF14161B)
@Composable
private fun StripVariantAPreview() = WidgetRemotePreview(WidgetKind.STRIP, DesignVariant.A)

@Preview(name = "STRIP - B Pixel Split", showBackground = true, backgroundColor = 0xFF14161B)
@Composable
private fun StripVariantBPreview() = WidgetRemotePreview(WidgetKind.STRIP, DesignVariant.B)

@Preview(name = "STRIP - C Hairline Ledger", showBackground = true, backgroundColor = 0xFF14161B)
@Composable
private fun StripVariantCPreview() = WidgetRemotePreview(WidgetKind.STRIP, DesignVariant.C)

@Preview(name = "GRADES - A Editorial", showBackground = true, backgroundColor = 0xFF14161B)
@Composable
private fun GradesVariantAPreview() = WidgetRemotePreview(WidgetKind.GRADES, DesignVariant.A)

@Preview(name = "GRADES - B Pixel Split", showBackground = true, backgroundColor = 0xFF14161B)
@Composable
private fun GradesVariantBPreview() = WidgetRemotePreview(WidgetKind.GRADES, DesignVariant.B)

@Preview(name = "GRADES - C Hairline Ledger", showBackground = true, backgroundColor = 0xFF14161B)
@Composable
private fun GradesVariantCPreview() = WidgetRemotePreview(WidgetKind.GRADES, DesignVariant.C)
