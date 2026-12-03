package campus.cats

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class IdentityScoreTest {
    @Test
    fun preservesTheMeaningOfScoresNearTheDecisionBoundary() {
        assertEquals("59.99%", identityScore(0.5999))
        assertEquals("略低于 60%", identityScore(0.59999))
        assertEquals("60%", identityScore(0.6))
        assertEquals("略高于 60%", identityScore(0.60001))
        assertEquals("60.01%", identityScore(0.6001))
    }

    @Test
    fun omitsInvalidScoresAndFormatsTheFullRange() {
        assertEquals("0%", identityScore(0.0))
        assertEquals("100%", identityScore(1.0))
        assertNull(identityScore(-0.1))
        assertNull(identityScore(Double.NaN))
    }
}
