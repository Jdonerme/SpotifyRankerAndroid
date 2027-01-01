package com.example

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import com.example.ui.rankings.DetailMetricTile
import com.example.ui.rankings.MetricDefinitions
import com.example.ui.theme.SpotifyRankerTheme
import kotlin.math.abs
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class DetailMetricTileLayoutTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun `tooltipped and plain DetailMetricTiles share equal width and height inside weighted Row`() {
        composeRule.setContent {
            SpotifyRankerTheme {
                Row(
                    modifier = Modifier.width(360.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    DetailMetricTile(
                        label = "Elo",
                        value = "1750",
                        accentColor = Color.Green,
                        modifier = Modifier
                            .weight(1f)
                            .testTag("tile_elo"),
                    )
                    DetailMetricTile(
                        label = "RD",
                        value = "95",
                        accentColor = Color.White,
                        infoTooltip = MetricDefinitions.ENTITY_RD,
                        modifier = Modifier
                            .weight(1f)
                            .testTag("tile_rd"),
                    )
                    DetailMetricTile(
                        label = "Matches",
                        value = "14",
                        accentColor = Color.White,
                        modifier = Modifier
                            .weight(1f)
                            .testTag("tile_matches"),
                    )
                }
            }
        }

        val eloBounds = composeRule.onNodeWithTag("tile_elo").getUnclippedBoundsInRoot()
        val rdBounds = composeRule.onNodeWithTag("tile_rd").getUnclippedBoundsInRoot()
        val matchesBounds = composeRule.onNodeWithTag("tile_matches").getUnclippedBoundsInRoot()

        // Each of the 3 tiles in a 360dp row with 2x8dp spacing should be ~(360 - 16) / 3 = ~114.6dp
        assertTrue("Expected Elo tile width ~114dp, got ${eloBounds.width}", eloBounds.width > 100.dp && eloBounds.width < 130.dp)
        assertTrue("Expected RD tile width ~114dp, got ${rdBounds.width}", rdBounds.width > 100.dp && rdBounds.width < 130.dp)
        assertTrue("Expected Matches tile width ~114dp, got ${matchesBounds.width}", matchesBounds.width > 100.dp && matchesBounds.width < 130.dp)
        assertTrue(
            "Expected equal heights across mixed plain/tooltip tiles, got elo=${eloBounds.height}, rd=${rdBounds.height}, matches=${matchesBounds.height}",
            abs(eloBounds.height.value - rdBounds.height.value) <= 1f &&
                abs(matchesBounds.height.value - rdBounds.height.value) <= 1f,
        )
    }

    @Test
    fun `three tooltipped DetailMetricTiles in a Row all stay equally sized`() {
        composeRule.setContent {
            SpotifyRankerTheme {
                Row(
                    modifier = Modifier.width(360.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    DetailMetricTile(
                        label = "Pure Elo",
                        value = "1900",
                        accentColor = Color.Green,
                        infoTooltip = MetricDefinitions.PURE_ELO,
                        modifier = Modifier
                            .weight(1f)
                            .testTag("tile_pure"),
                    )
                    DetailMetricTile(
                        label = "Hot Factor",
                        value = "1925",
                        accentColor = Color.Cyan,
                        infoTooltip = MetricDefinitions.HOT_FACTOR,
                        modifier = Modifier
                            .weight(1f)
                            .testTag("tile_hot"),
                    )
                    DetailMetricTile(
                        label = "RD",
                        value = "88",
                        accentColor = Color.White,
                        infoTooltip = MetricDefinitions.RD,
                        modifier = Modifier
                            .weight(1f)
                            .testTag("tile_rd_song"),
                    )
                }
            }
        }

        val pureWidth = composeRule.onNodeWithTag("tile_pure").getUnclippedBoundsInRoot().width
        val hotWidth = composeRule.onNodeWithTag("tile_hot").getUnclippedBoundsInRoot().width
        val rdWidth = composeRule.onNodeWithTag("tile_rd_song").getUnclippedBoundsInRoot().width

        assertTrue("Expected Pure Elo width ~114dp, got $pureWidth", pureWidth > 100.dp && pureWidth < 130.dp)
        assertTrue("Expected Hot Factor width ~114dp, got $hotWidth", hotWidth > 100.dp && hotWidth < 130.dp)
        assertTrue("Expected RD width ~114dp, got $rdWidth", rdWidth > 100.dp && rdWidth < 130.dp)
    }
}
