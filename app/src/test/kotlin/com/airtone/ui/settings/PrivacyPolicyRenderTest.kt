package com.airtone.ui.settings

import androidx.compose.ui.text.LinkAnnotation
import org.junit.Assert.assertEquals
import org.junit.Test

class PrivacyPolicyRenderTest {

    @Test
    fun `markdown markers are dropped and the title left to the dialog`() {
        val rendered = render("# AirTone privacy policy\n\nIntro.\n\n## Heading\n\n- **Bold** rest\n")
        assertEquals("Intro.\n\nHeading\n\n• Bold rest\n\n", rendered.text)
        assertEquals(1, rendered.spanStyles.count { rendered.text.substring(it.start, it.end) == "Bold" })
    }

    @Test
    fun `a bare link is clickable and leaves the full stop after it alone`() {
        val rendered = render("See https://github.com/ei-man/airtone/issues.")
        val links = rendered.getLinkAnnotations(0, rendered.length)
        assertEquals(listOf("https://github.com/ei-man/airtone/issues"), links.map { (it.item as LinkAnnotation.Url).url })
        assertEquals("See https://github.com/ei-man/airtone/issues.\n", rendered.text)
    }
}
