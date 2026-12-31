package coach

import kotlin.test.Test
import kotlin.test.assertEquals

class PaceTest {
    @Test
    fun padsSeconds() {
        assertEquals("5:42", formatPace(342))
        assertEquals("6:05", formatPace(365))
    }
}
