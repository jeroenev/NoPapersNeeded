package dev.npn.app.ui.icons

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.unit.dp

/**
 * The Material icons the app uses, by the names and styles of Compose's material-icons artifacts,
 * which hold every icon there is and are 38 MB of the desktop app. `mise material-icons` copies in
 * the ones the sources import: to use another, write its import (`dev.npn.app.ui.icons.filled.Foo`)
 * and run it. Icons that point along the reading direction are under [AutoMirrored].
 */
object Icons {
    object Filled

    object Outlined

    object AutoMirrored {
        object Filled

        object Outlined
    }
}

/** An icon on Material's 24 by 24 grid, drawn from SVG path data and built when first shown. */
internal fun materialIcon(
    name: String,
    vararg paths: String,
    autoMirror: Boolean = false,
    fillType: PathFillType = PathFillType.NonZero,
): Lazy<ImageVector> =
    lazy {
        ImageVector
            .Builder(
                name = name,
                defaultWidth = GRID.dp,
                defaultHeight = GRID.dp,
                viewportWidth = GRID,
                viewportHeight = GRID,
                autoMirror = autoMirror,
            ).apply {
                paths.forEach { path ->
                    addPath(
                        pathData = addPathNodes(path),
                        pathFillType = fillType,
                        fill = SolidColor(Color.Black),
                        strokeLineWidth = 1f,
                        strokeLineCap = StrokeCap.Butt,
                        strokeLineJoin = StrokeJoin.Bevel,
                        strokeLineMiter = 1f,
                    )
                }
            }.build()
    }

private const val GRID = 24f
