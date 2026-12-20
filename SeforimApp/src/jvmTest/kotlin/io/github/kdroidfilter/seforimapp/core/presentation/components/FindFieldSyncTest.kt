package io.github.kdroidfilter.seforimapp.core.presentation.components

import androidx.compose.ui.text.TextRange
import io.github.kdroidfilter.seforimapp.core.settings.AppSettings
import kotlin.test.Test
import kotlin.test.assertEquals

class FindFieldSyncTest {
    @Test
    fun `a query set from outside fills the field, selected`() {
        val tabId = "find-prefill-test"
        val field = AppSettings.findFieldState(tabId)
        AppSettings.setFindQuery(tabId, "בראשית")
        assertEquals("בראשית", field.text.toString())
        assertEquals(TextRange(0, 6), field.selection)
        assertEquals("בראשית", AppSettings.findQuery(tabId))
    }

    @Test
    fun `deleting to one letter stops the search and keeps the remaining letter`() {
        val tabId = "find-delete-test"
        AppSettings.setFindQuery(tabId, "בר")
        val field = AppSettings.findFieldState(tabId)
        field.edit { replace(1, length, "") }

        assertEquals("", AppSettings.findQuery(tabId))
        assertEquals("ב", field.text.toString())
        field.edit { append("א") }
        assertEquals("בא", AppSettings.findQuery(tabId))
    }
}
