package thysttv

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.dp
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalComposeUiApi::class)
class SpotlightLayoutTest {
    private val first = HelixItem(
        HelixKind.STREAM, "s1", "DarioMocciaTwitch",
        "Phantom Blade Zero · Reddit | 22:00 BurunduCrognoli | 23:00 Tomodachi | 00:00 Phantom Blade | #adv (autopromozione) !press",
        broadcasterId = "1", login = "dariomocciatwitch", gameName = "Phantom Blade Zero",
        viewers = 2882, live = true,
    )
    private val second = HelixItem(
        HelixKind.STREAM, "s2", "MarioSturniolo",
        "Just Chatting · MarioNelleFeste | Just Parling, Tomodachi [23:00]",
        broadcasterId = "2", login = "mariosturniolo", gameName = "Just Chatting",
        viewers = 608, live = true,
    )

    private fun allNodes(root: SemanticsNode): List<SemanticsNode> =
        listOf(root) + root.children.flatMap(::allNodes)

    @Test
    fun twoSpotlightsRenderSideBySideWithOverflowMenuAndLevelActions() {
        for (gridWidth in listOf(1168, 1248, 1419)) {
            val metrics = spotlightMetrics(gridWidth.toFloat(), 2)
            val shield = SpoilerShield().apply { protect(second, category = false, days = null) }
            val scene = ImageComposeScene(width = gridWidth, height = 320) {
                ThystTheme(ThemeChoice.Dark) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(SPOTLIGHT_GAP.dp)) {
                        for (item in listOf(first, second)) {
                            Spotlight(
                                item = item,
                                shield = shield,
                                shieldAll = false,
                                metrics = metrics,
                                allowChat = true,
                                following = true,
                                onTwitch = false,
                                notices = true,
                                onNotices = {},
                                favorite = true,
                                onOpen = {},
                                onWatch = {},
                                onFollow = {},
                                onFavorite = {},
                                drill = {},
                                chat = {},
                                onDownload = {},
                                onSeveral = {},
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
            }
            try {
                scene.render(1_000_000L)
                val nodes = allNodes(scene.semanticsOwners.first().unmergedRootSemanticsNode)
                val descriptions = nodes.flatMap { it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() }
                assertTrue("More actions for ${first.title}" in descriptions, "First spotlight exposes overflow menu at $gridWidth dp")
                assertTrue("More actions for ${second.title}" in descriptions, "Second spotlight exposes overflow menu at $gridWidth dp")

                // Both spotlights' action rows should sit at the same vertical position even when one is shielded.
                val moreNodes = nodes.filter { node ->
                    val desc = node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
                    desc.any { it.startsWith("More actions for ") }
                }
                assertEquals(2, moreNodes.size)
                assertEquals(moreNodes[0].boundsInRoot.top, moreNodes[1].boundsInRoot.top, "Actions stay aligned across unequal/shielded cards at $gridWidth dp")
                assertTrue(moreNodes[0].boundsInRoot.right < gridWidth / 2f + SPOTLIGHT_GAP, "First spotlight stays inside left half at $gridWidth dp")
                assertTrue(moreNodes[1].boundsInRoot.right <= gridWidth.toFloat() + 1f, "Second spotlight stays inside window at $gridWidth dp")
            } finally {
                scene.close()
            }
        }
    }
}
