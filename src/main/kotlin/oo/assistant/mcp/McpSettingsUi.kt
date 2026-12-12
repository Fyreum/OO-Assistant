package oo.assistant.mcp

import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.runBlockingCancellable
import com.intellij.openapi.ui.DialogPanel
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.ui.ToolbarDecorator
import com.intellij.ui.components.JBPasswordField
import com.intellij.ui.components.JBTextField
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.COLUMNS_LARGE
import com.intellij.ui.dsl.builder.bindItem
import com.intellij.ui.dsl.builder.bindSelected
import com.intellij.ui.dsl.builder.bindText
import com.intellij.ui.dsl.builder.columns
import com.intellij.ui.dsl.builder.panel
import com.intellij.ui.dsl.builder.rows
import com.intellij.ui.table.TableView
import com.intellij.util.ui.ColumnInfo
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.ListTableModel
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.util.Disposer
import java.awt.BorderLayout
import java.awt.Dimension
import javax.swing.JPanel
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.JComponent
import javax.swing.JLabel

/**
 * Tabelle der MCP-Server in den Einstellungen. Arbeitet auf einer Kopie; [apply] speichert Liste und Header-Werte
 * (Passwortspeicher) und baut die Verbindungen neu auf.
 */
class McpServersPanel {
    private var items: MutableList<McpServerConfig> = McpSettings.servers().toMutableList()
    /** Geänderte Header-Werte bis zum Übernehmen; `null` = löschen. */
    private val secrets = HashMap<String, String?>()

    private val model = ListTableModel<McpServerConfig>(
        object : ColumnInfo<McpServerConfig, Boolean>("Aktiv") {
            override fun valueOf(item: McpServerConfig) = item.enabled
            override fun getColumnClass(): Class<*> = Boolean::class.javaObjectType
            override fun isCellEditable(item: McpServerConfig) = true
            override fun setValue(item: McpServerConfig, value: Boolean) {
                replace(item, item.copy(enabled = value))
            }
            override fun getWidth(table: javax.swing.JTable) = JBUI.scale(50)
        },
        column("Name") { it.name },
        column("URL") { it.url },
        column("Status") { status(it) },
    )
    private val table = TableView(model).apply {
        setShowGrid(false)
        visibleRowCount = 5
        addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (e.clickCount == 2 && selectedColumn != 0) edit()
            }
        })
    }

    private val decorated: JComponent = ToolbarDecorator.createDecorator(table)
        .setAddAction { add() }
        .setEditAction { edit() }
        .setRemoveAction { remove() }
        .disableUpDownActions()
        .setPreferredSize(Dimension(JBUI.scale(600), JBUI.scale(150)))
        .createPanel()

    /** Aktualisiert die Statusspalte, solange die Einstellungen offen sind. */
    val component: JComponent = object : JPanel(BorderLayout()) {
        private var listening: Disposable? = null

        override fun addNotify() {
            super.addNotify()
            val disposable = Disposer.newDisposable("OO Assistant MCP settings")
            McpManager.get().addListener(disposable) {
                ApplicationManager.getApplication().invokeLater({ model.fireTableDataChanged() }, ModalityState.any())
            }
            listening = disposable
        }

        override fun removeNotify() {
            listening?.let { Disposer.dispose(it) }
            listening = null
            super.removeNotify()
        }
    }.apply { add(decorated, BorderLayout.CENTER) }

    init {
        model.items = items.toList()
    }

    fun isModified(): Boolean = items != McpSettings.servers() || secrets.isNotEmpty()

    fun reset() {
        items = McpSettings.servers().toMutableList()
        secrets.clear()
        model.items = items.toList()
    }

    fun apply() {
        val removed = McpSettings.servers().map { it.id }.toSet() - items.map { it.id }.toSet()
        McpSettings.save(items)
        removed.forEach { McpSecrets.delete(it) }
        secrets.forEach { (id, value) -> if (value == null) McpSecrets.delete(id) else McpSecrets.save(id, value) }
        secrets.clear()
        McpManager.get().reload()
    }

    private fun add() {
        val dialog = McpServerDialog(McpServerConfig(name = "", url = ""), "", isNew = true)
        if (!dialog.showAndGet()) return
        val created = dialog.result()
        items += created
        secrets[created.id] = dialog.secret()
        model.items = items.toList()
    }

    private fun edit() {
        val selected = table.selectedObject ?: return
        val secret = secrets[selected.id] ?: loadSecret(selected)
        val dialog = McpServerDialog(selected, secret, isNew = false)
        if (!dialog.showAndGet()) return
        replace(selected, dialog.result())
        if (dialog.secret() != secret) secrets[selected.id] = dialog.secret()
    }

    private fun remove() {
        val selected = table.selectedObject ?: return
        items.removeIf { it.id == selected.id }
        secrets.remove(selected.id)
        model.items = items.toList()
    }

    private fun replace(old: McpServerConfig, new: McpServerConfig) {
        val index = items.indexOfFirst { it.id == old.id }
        if (index >= 0) items[index] = new
        model.items = items.toList()
    }

    private fun status(config: McpServerConfig): String {
        if (config != McpSettings.servers().firstOrNull { it.id == config.id }) return "geändert – nach „Übernehmen“"
        return when (val status = McpManager.get().status(config.id)) {
            null -> ""
            McpManager.Status.Disabled -> "deaktiviert"
            McpManager.Status.Connecting -> "verbinde …"
            is McpManager.Status.Connected -> "✓ ${status.tools} Tools" + (status.serverInfo?.let { " ($it)" } ?: "")
            is McpManager.Status.Failed -> "✗ " + status.message.take(120)
        }
    }

    private fun column(name: String, value: (McpServerConfig) -> String) = object : ColumnInfo<McpServerConfig, String>(name) {
        override fun valueOf(item: McpServerConfig) = value(item)
    }

    private fun loadSecret(config: McpServerConfig): String =
        if (config.authHeader.isBlank()) "" else ProgressManager.getInstance().runProcessWithProgressSynchronously<String, RuntimeException>(
            { McpSecrets.load(config.id) }, "Lade Zugangsdaten…", false, null,
        )
}

/** Anlegen/Bearbeiten eines MCP-Servers inklusive Verbindungstest. */
class McpServerDialog(private val initial: McpServerConfig, initialSecret: String, isNew: Boolean) : DialogWrapper(true) {
    private var name = initial.name
    private var url = initial.url
    private var enabled = initial.enabled
    private var authHeader = initial.authHeader
    private var secret = initialSecret
    private var access = initial.access
    private var confirmWrites = initial.confirmWrites
    private var disabledTools = initial.disabledTools.joinToString("\n")

    private lateinit var nameField: JBTextField
    private lateinit var urlField: JBTextField
    private lateinit var headerField: JBTextField
    private lateinit var secretField: JBPasswordField
    private lateinit var testResult: JLabel
    private lateinit var form: DialogPanel

    init {
        title = if (isNew) "MCP-Server hinzufügen" else "MCP-Server bearbeiten"
        init()
    }

    override fun createCenterPanel(): JComponent {
        form = panel {
            row("Name:") {
                nameField = textField().bindText(::name).columns(COLUMNS_LARGE)
                    .comment("Kurzname, erscheint in Tool-Namen (mcp__name__tool), z. B. jira").component
            }
            row("URL:") {
                urlField = textField().bindText(::url).columns(COLUMNS_LARGE)
                    .comment("Streamable-HTTP-Endpunkt, z. B. https://mcp.intern.example/mcp. Selbst signierte Zertifikate " +
                        "unter Einstellungen › Tools › Server Certificates hinterlegen bzw. beim ersten Zugriff bestätigen.").component
            }
            row { checkBox("Aktiv").bindSelected(::enabled) }
            group("Anmeldung") {
                row("Header:") {
                    headerField = textField().bindText(::authHeader)
                        .comment("z. B. Authorization oder X-API-Key; leer = ohne Anmeldung").component
                }
                row("Wert:") {
                    secretField = passwordField().bindText(::secret).columns(COLUMNS_LARGE)
                        .comment("z. B. „Bearer &lt;Token&gt;“. Liegt im Passwortspeicher der IDE, nicht in den Einstellungsdateien.").component
                }
            }
            group("Tools") {
                row("Einstufung:") {
                    comboBox(McpAccess.entries).bindItem({ access }, { access = it ?: McpAccess.ANNOTATIONS })
                        .comment("Lesende Tools stehen in allen Modi zur Verfügung, schreibende nur im Code-Modus.")
                }
                row { checkBox("Schreibende Tools vor jedem Aufruf bestätigen").bindSelected(::confirmWrites) }
                row { label("Ausgeblendete Tools (ein Name pro Zeile):") }
                row { textArea().bindText(::disabledTools).rows(3).align(AlignX.FILL) }
            }
            row {
                button("Verbindung testen") { test() }
                testResult = label("").component
            }
        }
        return form
    }

    override fun doValidate(): ValidationInfo? {
        if (nameField.text.isBlank()) return ValidationInfo("Name fehlt", nameField)
        try {
            McpClient.parseUrl(urlField.text)
        } catch (e: McpException) {
            return ValidationInfo(e.message.orEmpty(), urlField)
        }
        val header = headerField.text.trim()
        if (header.isNotEmpty() && !Regex("[A-Za-z0-9!#$%&'*+.^_`|~-]+").matches(header)) return ValidationInfo("Ungültiger Header-Name", headerField)
        return null
    }

    fun result(): McpServerConfig = initial.copy(
        name = name.trim(),
        url = url.trim(),
        enabled = enabled,
        authHeader = authHeader.trim(),
        access = access,
        confirmWrites = confirmWrites,
        disabledTools = disabledTools.lines().map { it.trim() }.filter { it.isNotEmpty() },
    )

    fun secret(): String = secret.trim()

    private fun test() {
        val validation = doValidate()
        if (validation != null) {
            testResult.text = "✗ " + validation.message
            return
        }
        val client = McpClient(urlField.text.trim(), headerField.text.trim(), String(secretField.password).trim(), McpManager.timeout())
        val result = ProgressManager.getInstance().runProcessWithProgressSynchronously<Result<List<McpTool>>, RuntimeException>({
            runCatching { runBlockingCancellable { client.listTools().also { client.close() } } }
        }, "MCP-Server testen…", true, null)
        result.onSuccess { tools ->
            val names = tools.map { it.name }.sorted()
            val shown = names.take(8).joinToString(", ") + if (names.size > 8) ", …" else ""
            testResult.text = "✓ ${client.serverInfo ?: "Verbunden"} – ${tools.size} Tools" + if (shown.isNotEmpty()) ": $shown" else ""
            testResult.toolTipText = names.joinToString("\n")
        }.onFailure { e ->
            testResult.text = "✗ " + (e.message ?: e.javaClass.simpleName).take(200)
        }
    }
}
