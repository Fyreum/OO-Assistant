package oo.assistant.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.EDT
import com.intellij.openapi.ui.popup.JBPopup
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.ui.popup.JBPopupListener
import com.intellij.openapi.ui.popup.LightweightWindowEvent
import com.intellij.openapi.util.text.StringUtil
import com.intellij.ui.AnimatedIcon
import com.intellij.ui.JBColor
import com.intellij.ui.awt.RelativePoint
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.panels.HorizontalLayout
import com.intellij.util.ui.JBUI
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import oo.assistant.llm.KeyQuota
import oo.assistant.llm.LiteLlmClient
import oo.assistant.settings.CredentialsStore
import java.awt.BasicStroke
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.Dimension
import java.awt.Font
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.Point
import java.awt.RenderingHints
import java.awt.geom.Arc2D
import java.awt.geom.Ellipse2D
import java.awt.geom.RoundRectangle2D
import java.text.NumberFormat
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Currency
import java.util.Locale
import javax.swing.Icon
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.SwingConstants

/** Ladezustand des Key-Budgets. */
sealed interface QuotaState {
    data object Unknown : QuotaState
    data class Loaded(val quota: KeyQuota, val fetchedAt: Instant) : QuotaState
    data class Failed(val message: String) : QuotaState
}

/**
 * Budget-Anzeige des API-Keys in der Optionsleiste: Ring-Icon mit dem verbleibenden Anteil,
 * Klick öffnet ein Popover mit Verbrauch, Limit und nächster Erneuerung.
 */
class QuotaButton : FlatButton(icon = QuotaGaugeIcon()), Disposable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.EDT)
    private val gauge get() = icon as QuotaGaugeIcon
    private var job: Job? = null
    private var popup: JBPopup? = null
    private var popupContent: JPanel? = null

    var state: QuotaState = QuotaState.Unknown
        private set

    private var loading = false
    /** Fehler des letzten Nachladens, falls noch ein älterer gültiger Stand angezeigt wird. */
    private var lastError: String? = null
    /** Klick auf den Button schließt ein offenes Popover (das sich schon beim Mausdruck schließt) statt es neu zu öffnen. */
    private var closedAt = 0L

    init {
        border = JBUI.Borders.empty(3)
        updateIndicator()
    }

    /**
     * Lädt das Budget neu. Ohne [force] wird ein höchstens [MAX_AGE] alter Stand beibehalten.
     */
    fun refresh(force: Boolean = true) {
        if (job?.isActive == true) return
        val current = state
        if (!force && current is QuotaState.Loaded && Duration.between(current.fetchedAt, Instant.now()) < MAX_AGE) return
        loading = true
        updatePopup()
        job = scope.launch {
            val result = try {
                val connection = withContext(Dispatchers.IO) { CredentialsStore.load() }
                if (!connection.isComplete) {
                    QuotaState.Failed("LiteLLM-URL oder API-Key fehlt. Bitte in den Einstellungen eintragen.")
                } else {
                    QuotaState.Loaded(LiteLlmClient(connection).keyInfo(), Instant.now())
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                QuotaState.Failed(e.message ?: e.javaClass.simpleName)
            }
            loading = false
            // Ein fehlgeschlagenes Nachladen überschreibt keinen gültigen Stand, wird aber im Popover angezeigt
            lastError = (result as? QuotaState.Failed)?.message
            if (result is QuotaState.Loaded || state !is QuotaState.Loaded) state = result
            updateIndicator()
            updatePopup()
        }
    }

    override fun onClick() {
        popup?.takeIf { it.isVisible }?.let { it.cancel(); return }
        if (System.currentTimeMillis() - closedAt < REOPEN_GUARD_MS) return
        val content = createPopupContent()
        popupContent = content
        val created = JBPopupFactory.getInstance().createComponentPopupBuilder(content, null)
            .setRequestFocus(false)
            .setFocusable(false)
            .setCancelOnClickOutside(true)
            .setMovable(false)
            .setResizable(false)
            .createPopup()
        created.addListener(object : JBPopupListener {
            override fun onClosed(event: LightweightWindowEvent) {
                active = false
                closedAt = System.currentTimeMillis()
                popup = null
                popupContent = null
            }
        })
        popup = created
        active = true
        created.show(popupLocation(content.preferredSize))
        refresh(force = true)
    }

    internal fun createPopupContent(): JPanel = JPanel(BorderLayout()).apply {
        border = JBUI.Borders.empty(12, 14, 10, 14)
        fillPopup(this)
    }

    /** Setzt einen Stand ohne Netzwerkzugriff (UI-Vorschau). */
    internal fun showForPreview(value: QuotaState) {
        state = value
        updateIndicator()
    }

    /** Oberhalb des Buttons, rechtsbündig (der Button sitzt am rechten Rand des Fensters). */
    private fun popupLocation(size: Dimension): RelativePoint =
        RelativePoint(this, Point(width - size.width, -size.height - JBUI.scale(4)))

    private fun updatePopup() {
        val p = popup?.takeIf { it.isVisible } ?: return
        val content = popupContent ?: return
        fillPopup(content)
        p.pack(true, true)
        p.setLocation(popupLocation(p.content.preferredSize).screenPoint)
    }

    private fun updateIndicator() {
        val s = state
        gauge.fraction = (s as? QuotaState.Loaded)?.quota?.let { q -> q.usedFraction?.let { 1.0 - it } }
        gauge.color = (s as? QuotaState.Loaded)?.quota?.let(::accentFor) ?: ChatTheme.muted
        toolTipText = when (s) {
            QuotaState.Unknown -> "API-Key-Budget"
            is QuotaState.Failed -> "API-Key-Budget nicht verfügbar"
            is QuotaState.Loaded -> s.quota.let { q ->
                if (q.maxBudget == null) "API-Key-Budget: ${money(q.spend)} verbraucht, kein Limit"
                else "API-Key-Budget: ${percent(1.0 - (q.usedFraction ?: 0.0))} übrig"
            }
        }
        repaint()
    }

    // ------------------------------------------------------------------ Popover-Inhalt

    private fun fillPopup(content: JPanel) {
        content.removeAll()
        val rows = JPanel(StackLayout(JBUI.scale(6))).apply { isOpaque = false }

        // Kopf: Titel + Aktualisieren
        val header = JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
            isOpaque = false
            add(label("API-Key-Budget", bold = true), BorderLayout.CENTER)
            add(FlatButton(icon = if (loading) AnimatedIcon.Default.INSTANCE else AllIcons.Actions.Refresh, tooltip = "Aktualisieren", compact = true) {
                refresh(force = true)
            }.apply { isEnabled = !loading }, BorderLayout.EAST)
        }
        rows.add(header)

        when (val s = state) {
            QuotaState.Unknown -> rows.add(label("Wird geladen…", muted = true))
            is QuotaState.Failed -> rows.add(wrapped(s.message, ChatTheme.error))
            is QuotaState.Loaded -> addQuotaRows(rows, s)
        }
        val error = lastError
        if (error != null && state is QuotaState.Loaded) rows.add(wrapped("Aktualisierung fehlgeschlagen: $error", ChatTheme.error))

        content.add(rows, BorderLayout.CENTER)
        content.preferredSize = null
        content.preferredSize = Dimension(JBUI.scale(POPUP_WIDTH), content.preferredSize.height)
        content.revalidate()
        content.repaint()
    }

    private fun addQuotaRows(rows: JPanel, loaded: QuotaState.Loaded) {
        val q = loaded.quota
        q.keyAlias?.let { rows.add(label(it, muted = true)) }
        val accent = accentFor(q)
        val used = q.usedFraction
        val limit = q.maxBudget

        // Große Kennzahl wie im T3-Code-Panel: „77 % übrig“ bzw. Verbrauch ohne Limit
        val headline = if (used != null) percent(1.0 - used) else money(q.spend)
        val caption = if (used != null) "übrig" else "verbraucht"
        rows.add(JPanel(HorizontalLayout(JBUI.scale(6), SwingConstants.BOTTOM)).apply {
            isOpaque = false
            border = JBUI.Borders.emptyTop(2)
            add(JBLabel(headline).apply {
                font = ChatTheme.font().deriveFont(Font.BOLD, ChatTheme.fontSize() * 1.8f)
                foreground = if (used != null && used >= 0.8) accent else ChatTheme.foreground
            })
            add(label(caption, muted = true).apply { verticalAlignment = JBLabel.BOTTOM; border = JBUI.Borders.emptyBottom(3) })
        })

        if (used != null && limit != null) {
            rows.add(QuotaBar(1.0 - used, accent))
            rows.add(label("${money(q.spend)} / ${money(limit)} verbraucht"))
        } else {
            rows.add(label("Kein Limit für diesen Key", muted = true))
        }

        q.budgetResetAt?.let { reset ->
            val left = Duration.between(Instant.now(), reset)
            val at = reset.atZone(ZoneId.systemDefault())
            val date = (if (at.year == java.time.Year.now().value) SHORT_DATE_TIME else DATE_TIME).format(at)
            rows.add(label(if (left.isNegative) "Erneuert am $date" else "Erneuert in ${duration(left)} ($date)", muted = true))
        }
        q.budgetDuration?.let { budgetPeriod(it) }?.let { rows.add(label("Budget-Zeitraum: $it", muted = true)) }
        rows.add(label(if (loading) "Aktualisiere…" else "Stand ${TIME.format(loaded.fetchedAt.atZone(ZoneId.systemDefault()))}", muted = true).apply {
            border = JBUI.Borders.emptyTop(4)
        })
    }

    private fun label(text: String, muted: Boolean = false, bold: Boolean = false) = JBLabel(text).apply {
        font = if (bold) ChatTheme.font().deriveFont(Font.BOLD) else ChatTheme.smallFont()
        foreground = if (muted) ChatTheme.muted else ChatTheme.foreground
    }

    /** Mehrzeiliger Text (z. B. Fehlermeldungen) mit fester Breite. */
    private fun wrapped(text: String, color: Color) = JBLabel(
        "<html><div style=\"width:${JBUI.scale(POPUP_WIDTH - 32)}px\">${StringUtil.escapeXmlEntities(text.take(400))}</div></html>",
    ).apply {
        font = ChatTheme.smallFont()
        foreground = color
    }

    override fun dispose() {
        popup?.cancel()
        scope.cancel()
    }

    companion object {
        private const val POPUP_WIDTH = 280
        private const val REOPEN_GUARD_MS = 250L
        private val MAX_AGE: Duration = Duration.ofSeconds(30)
        private val DATE_TIME = DateTimeFormatter.ofPattern("dd.MM.yyyy, HH:mm")
        private val SHORT_DATE_TIME = DateTimeFormatter.ofPattern("dd.MM., HH:mm")
        private val TIME = DateTimeFormatter.ofPattern("HH:mm:ss")
        private val WARNING = JBColor(0xB86E00, 0xE0A04A)

        /** Farbe nach verbleibendem Budget: normal, ab 80 % Verbrauch Warnung, ab 100 % Fehler. */
        fun accentFor(q: KeyQuota): Color {
            val used = q.usedFraction ?: return ChatTheme.link
            return when {
                used >= 1.0 -> ChatTheme.error
                used >= 0.8 -> WARNING
                else -> ChatTheme.link
            }
        }

        fun money(value: Double): String {
            if (value > 0 && value < 0.01) return "< ${money(0.01)}"
            return NumberFormat.getCurrencyInstance(Locale.GERMANY).apply {
                currency = Currency.getInstance("USD")
                minimumFractionDigits = 2
                maximumFractionDigits = 2
            }.format(value)
        }

        fun percent(fraction: Double): String {
            val p = fraction * 100
            return when {
                p > 0 && p < 1 -> "< 1 %"
                else -> "${p.toInt().coerceIn(0, 100)} %"
            }
        }

        /** Restzeit kompakt wie „4 Std. 3 Min.“ bzw. „12 T. 5 Std.“. */
        fun duration(d: Duration): String {
            val days = d.toDays()
            val hours = d.toHoursPart()
            val minutes = d.toMinutesPart()
            return when {
                days > 0 -> "$days T. $hours Std."
                hours > 0 -> "$hours Std. $minutes Min."
                else -> "${minutes.coerceAtLeast(1)} Min."
            }
        }

        /** LiteLLM-Zeiträume wie `30d`, `1mo`, `24h` lesbar machen. */
        fun budgetPeriod(value: String): String? {
            val m = Regex("""^\s*(\d+)\s*(mo|[smhdw])\s*$""").matchEntire(value) ?: return value.takeIf { it.isNotBlank() }
            val n = m.groupValues[1].toInt()
            return when (m.groupValues[2]) {
                "s" -> "$n Sek."
                "m" -> "$n Min."
                "h" -> if (n == 1) "1 Stunde" else "$n Stunden"
                "d" -> if (n == 1) "1 Tag" else "$n Tage"
                "w" -> if (n == 1) "1 Woche" else "$n Wochen"
                else -> if (n == 1) "1 Monat" else "$n Monate"
            }
        }
    }
}

/** Ring-Icon: Anteil [fraction] (0..1) als Bogen in [color], ohne Wert nur die Spur. */
class QuotaGaugeIcon(var fraction: Double? = null, var color: Color = ChatTheme.muted) : Icon {
    override fun getIconWidth(): Int = JBUI.scale(SIZE)
    override fun getIconHeight(): Int = JBUI.scale(SIZE)

    override fun paintIcon(c: Component?, g: Graphics, x: Int, y: Int) {
        val g2 = g.create() as Graphics2D
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g2.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE)
            val stroke = JBUI.scale(2f)
            val pad = JBUI.scale(2f) + stroke / 2
            val d = iconWidth - 2 * pad
            val ox = x + pad
            val oy = y + pad
            g2.stroke = BasicStroke(stroke, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
            g2.color = ChatTheme.cardBorder
            g2.draw(Ellipse2D.Float(ox, oy, d, d))
            val f = fraction
            if (f != null && f > 0) {
                g2.color = color
                // Im Uhrzeigersinn ab 12 Uhr
                g2.draw(Arc2D.Float(ox, oy, d, d, 90f, (-360 * f.coerceIn(0.0, 1.0)).toFloat(), Arc2D.OPEN))
            } else if (f == null) {
                g2.color = ChatTheme.muted
                g2.fill(Ellipse2D.Float(ox + d / 2 - stroke / 2, oy + d / 2 - stroke / 2, stroke, stroke))
            }
        } finally {
            g2.dispose()
        }
    }

    private companion object {
        const val SIZE = 16
    }
}

/** Fortschrittsbalken für das verbleibende Budget. */
private class QuotaBar(private val fraction: Double, private val color: Color) : JComponent() {
    override fun getPreferredSize(): Dimension = Dimension(JBUI.scale(100), JBUI.scale(8))

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            val h = height.toFloat()
            val arc = h
            g2.color = ChatTheme.cardBorder
            g2.fill(RoundRectangle2D.Float(0f, 0f, width.toFloat(), h, arc, arc))
            val w = (width * fraction.coerceIn(0.0, 1.0)).toFloat()
            if (w > 0) {
                g2.color = color
                g2.fill(RoundRectangle2D.Float(0f, 0f, w.coerceAtLeast(h), h, arc, arc))
            }
        } finally {
            g2.dispose()
        }
    }
}
