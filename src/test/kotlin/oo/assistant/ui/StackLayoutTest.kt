package oo.assistant.ui

import org.junit.Assert.assertEquals
import org.junit.Test
import java.awt.BorderLayout
import java.awt.Dimension
import javax.swing.JComponent
import javax.swing.JPanel

class StackLayoutTest {

    /** Wie umbrechender Text: je schmaler, desto höher (100 px Text, 10 px je Zeile). */
    private class Wrapping : JComponent() {
        override fun getPreferredSize(): Dimension {
            if (width <= 0) return Dimension(100, 10)
            return Dimension(width, 10 * ((100 + width - 1) / width))
        }
    }

    @Test
    fun `nested width-dependent content reports its height on the first layout`() {
        // Aufbau wie der Einrichtungshinweis: Stapel → Halter (BorderLayout) → Karte (BorderLayout) → Stapel → Text
        val text = Wrapping()
        val inner = JPanel(StackLayout()).apply { add(text) }
        val card = JPanel(BorderLayout()).apply { add(inner, BorderLayout.CENTER) }
        val holder = JPanel(BorderLayout()).apply { add(card, BorderLayout.CENTER) }
        val outer = JPanel(StackLayout()).apply { add(holder) }

        outer.setSize(50, 1)
        // Bei 50 px Breite bricht der Text auf zwei Zeilen um
        assertEquals(20, outer.preferredSize.height)
        outer.doLayout()
        assertEquals(20, holder.height)
    }
}
