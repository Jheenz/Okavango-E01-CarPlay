package com.coorlay

import org.junit.Assert.assertEquals
import org.junit.Test

class UiTextTest {
    @Test fun everySystemShowsEnglish() {
        assertEquals("Settings", UiText.tr("Settings"))
    }
}
