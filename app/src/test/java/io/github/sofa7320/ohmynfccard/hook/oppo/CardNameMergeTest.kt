package io.github.sofa7320.ohmynfccard.hook.oppo

import io.github.sofa7320.ohmynfccard.hook.CardIdentity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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

    @Test
    fun `nfc displayName takes precedence over stale entrance cardName`() {
        assertEquals(
            "新名称A",
            resolveObservedCardName(
                isEntranceModel = false,
                ownName = "新名称A",
                authoritativeName = null,
                entranceName = "旧名称A",
            ),
        )
    }

    @Test
    fun `entrance model does not overwrite authoritative nfc displayName`() {
        assertEquals(
            "新名称B",
            resolveObservedCardName(
                isEntranceModel = true,
                ownName = "旧名称B",
                authoritativeName = "新名称B",
                entranceName = "旧名称B",
            ),
        )
    }

    @Test
    fun `blank nfc displayName falls back to entrance cardName`() {
        assertEquals(
            "旧名称A",
            resolveObservedCardName(
                isEntranceModel = false,
                ownName = "",
                authoritativeName = null,
                entranceName = "旧名称A",
            ),
        )
    }

    @Test
    fun `two distinct AID cards sharing default cover url are not deduped`() {
        assertFalse(
            canDedupeByFaceUrl(
                "A0000000000000000000000000034D02",
                "A0000000000000000000000000034D05",
            ),
        )
    }

    @Test
    fun `non-AID alias can still dedupe against real AID card`() {
        assertTrue(
            canDedupeByFaceUrl(
                "A0000000000000000000000000034D02",
                "oppodoor_02",
            ),
        )
    }

    @Test
    fun `two non-AID identities are not deduped`() {
        assertFalse(canDedupeByFaceUrl("oppodoor_02", "oppodoor_05"))
    }

    private val doorA = CardIdentity("access", "A0000000000000000000000000034D02", "新名称A")
    private val doorB = CardIdentity("access", "A0000000000000000000000000034D05", "新名称B")

    @Test
    fun `shared cover url between two AID cards is a conflict`() {
        assertTrue(isUrlAliasConflict(doorA, doorB))
    }

    @Test
    fun `same card or alias remap is not a url conflict`() {
        assertFalse(isUrlAliasConflict(null, doorA))
        assertFalse(isUrlAliasConflict(doorA, doorA.copy(type = "ebike")))
        assertFalse(isUrlAliasConflict(CardIdentity("access", "oppodoor_02", "x"), doorA))
    }

    @Test
    fun `explicit rename replaces cached authoritative name`() {
        val names = HashMap<String, String>()
        rememberAuthoritativeName(names, doorA.id, "旧名称A")
        rememberAuthoritativeName(names, doorA.id, "新名称A")
        assertEquals(
            "新名称A",
            resolveObservedCardName(true, "旧名称A", names[doorA.id], "旧名称A"),
        )
    }

    @Test
    fun `blank or identity-like name does not clobber cache`() {
        val names = HashMap<String, String>()
        rememberAuthoritativeName(names, doorA.id, "新名称A")
        rememberAuthoritativeName(names, doorA.id, "  ")
        rememberAuthoritativeName(names, doorA.id, doorA.id)
        assertEquals("新名称A", names[doorA.id])
    }

    @Test
    fun `removed then re-added card does not reuse stale name`() {
        val names = HashMap<String, String>()
        rememberAuthoritativeName(names, doorA.id, "新名称A")
        forgetAuthoritativeName(names, doorA.id)
        assertEquals(
            "默认名称",
            resolveObservedCardName(true, "默认名称", names[doorA.id], "默认名称"),
        )
    }
}
