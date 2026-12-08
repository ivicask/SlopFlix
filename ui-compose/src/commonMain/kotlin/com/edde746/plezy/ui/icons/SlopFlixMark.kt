package com.edde746.plezy.ui.icons

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp

/** Width over height of [SlopFlixMark]. */
internal const val SLOPFLIX_MARK_ASPECT = 520f / 700f

/**
 * SlopFlix's mark, in its own colours: a play triangle melting into drips, with an AI sparkle. The launcher icons
 * (res/mipmap-*) draw the same shape.
 */
internal val SlopFlixMark: ImageVector by lazy(LazyThreadSafetyMode.NONE) {
    val brush = Brush.linearGradient(listOf(Color(0xFFFF463C), Color(0xFFFF961E)), start = Offset(0f, 210f), end = Offset(0f, 910f))
    val shapes = listOf(
        "M370,300L712,495L370,690Z",
        "M372,657.5H412V807.5H372Z",
        "M367,807.5A25,25 0 1,1 417,807.5A25,25 0 1,1 367,807.5Z",
        "M447,613H493V828H447Z",
        "M441.2,828A28.8,28.8 0 1,1 498.8,828A28.8,28.8 0 1,1 441.2,828Z",
        "M541,561.7H579V681.7H541Z",
        "M536.2,681.7A23.8,23.8 0 1,1 583.8,681.7A23.8,23.8 0 1,1 536.2,681.7Z",
        "M621,518.3H651V588.3H621Z",
        "M617.2,588.3A18.8,18.8 0 1,1 654.8,588.3A18.8,18.8 0 1,1 617.2,588.3Z",
        "M453,884A17,21 0 1,1 487,884A17,21 0 1,1 453,884Z",
        "M720,222L736,284L798,300L736,316L720,378L704,316L642,300L704,284Z",
        "M816,358L823,381L846,388L823,395L816,418L809,395L786,388L809,381Z",
    )
    val builder = ImageVector.Builder(defaultWidth = 52.dp, defaultHeight = 70.dp, viewportWidth = 520f, viewportHeight = 700f)
        .addGroup(translationX = -340f, translationY = -210f)
    shapes.forEachIndexed { i, path ->
        // The triangle gets a round-joined stroke of its own colour, which rounds its corners.
        if (i == 0) {
            builder.addPath(pathNodes(path), fill = brush, stroke = brush, strokeLineWidth = 28f, strokeLineJoin = StrokeJoin.Round)
        } else {
            builder.addPath(pathNodes(path), fill = brush)
        }
    }
    builder.clearGroup().build()
}
