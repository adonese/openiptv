package dev.mohamed.openiptv.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProviderEpgDraftTest {
    @Test
    fun derivedXmltvClearsWhenPlainM3uQuickSetupReplacesXtreamSetup() {
        val draft = ProviderEpgDraft()
            .applyDerived("https://iptv.example.test/xmltv.php?username=demo&password=secret")
            .clearDerived()

        assertEquals("", draft.value)
        assertFalse(draft.userEdited)
    }

    @Test
    fun userEditedXmltvSurvivesDerivedQuickSetupChanges() {
        val draft = ProviderEpgDraft()
            .applyDerived("https://iptv.example.test/xmltv.php?username=demo&password=secret")
            .applyUser("https://guide.example.test/custom.xml")
            .applyDerived("https://other.example.test/xmltv.php?username=other&password=secret")
            .clearDerived()

        assertEquals("https://guide.example.test/custom.xml", draft.value)
        assertTrue(draft.userEdited)
    }
}
