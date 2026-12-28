package io.github.sofa7320.ohmynfccard.hook.oppo

import io.github.sofa7320.ohmynfccard.hook.CardIdentity
import org.junit.Assert.assertEquals
import org.junit.Test

class CardNameMergeTest {
    private val access = CardIdentity(
        type = "access",
        id = "A0000000000000000000000000034D02",
        name = "A0000000000000000000000000034D02",
    )

    @Test
    fun `placeholder identity name does not overwrite real name`() {
        assertEquals(
            "学校一卡通",
            resolveCardName("学校一卡通", access.id, access),
        )
    }

    @Test
    fun `blank incoming name keeps previous real name`() {
        assertEquals("学校一卡通", resolveCardName("学校一卡通", "", access))
    }

    @Test
    fun `real incoming name replaces placeholder`() {
        assertEquals("学校一卡通", resolveCardName(access.id, "学校一卡通", access))
    }

    @Test
    fun `both placeholders fall back to incoming identity name`() {
        assertEquals(access.id, resolveCardName("", "", access))
    }
}
