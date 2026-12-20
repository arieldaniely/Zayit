package io.github.kdroidfilter.seforimapp.features.bookcontent.ui.panels.bookcontent.views

import androidx.compose.foundation.background
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.sp
import io.github.kdroidfilter.seforim.htmlparser.buildAnnotatedFromHtml
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ReferenceLinkUnderlineTest {
    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `plain bold italic and small Hebrew links share the same underline position`() =
        runComposeUiTest {
            val html =
                """טקסט <a class="ref" href="seforim://line/1">רגיל</a> """ +
                    """<a class="ref" href="seforim://line/2"><b>מודגש</b></a> """ +
                    """<a class="ref" href="seforim://line/3"><i>נטוי</i></a> """ +
                    """<a class="ref" href="seforim://line/4"><small>קטן</small></a>"""
            val text = buildAnnotatedFromHtml(html, 20f, boldScale = 1.5f, underlineLinksOnHover = false)
            lateinit var layout: TextLayoutResult
            setContent {
                var textLayout by remember { mutableStateOf<TextLayoutResult?>(null) }
                BasicText(
                    text = text,
                    modifier = Modifier.testTag("reference-text").background(Color.White).referenceLinkUnderline(text) { textLayout },
                    style = TextStyle(color = Color.Black, lineHeight = 40.sp),
                    onTextLayout = { result ->
                        textLayout = result
                        layout = result
                    },
                )
            }
            val node = onNodeWithTag("reference-text")
            runOnIdle { assertEquals(1, layout.lineCount) }
            node.performMouseInput { moveTo(layout.getBoundingBox(0).center) }
            val unhovered = node.captureToImage().toPixelMap()
            val underlineRows =
                text.getLinkAnnotations(0, text.length).map { link ->
                    node.performMouseInput { moveTo(layout.getBoundingBox(link.start).center) }
                    val hovered = node.captureToImage().toPixelMap()
                    (0 until hovered.height).filter { y ->
                        (0 until hovered.width).any { x -> hovered[x, y] != unhovered[x, y] }
                    }
                }
            assertEquals(4, underlineRows.size)
            assertTrue(underlineRows.first().isNotEmpty())
            assertEquals(1, underlineRows.distinct().size)
            assertTrue(underlineRows.first().first() > layout.firstBaseline)
        }
}
