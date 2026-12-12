package oo.assistant.php

import com.intellij.openapi.application.smartReadAction
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiElement
import com.jetbrains.php.PhpIndex
import com.jetbrains.php.lang.psi.elements.PhpClass
import kotlinx.serialization.json.JsonObject
import oo.assistant.sandbox.ToolInputException
import oo.assistant.tools.AgentTool
import oo.assistant.tools.AgentToolProvider
import oo.assistant.tools.ToolAccess
import oo.assistant.tools.ToolContext
import oo.assistant.tools.ToolResult
import oo.assistant.tools.ToolSupport
import oo.assistant.tools.optString
import oo.assistant.tools.reqString
import oo.assistant.tools.schema

/** PHP-spezifische Tools über den PhpIndex (nur wenn das PHP-Plugin aktiv ist). */
class PhpToolsProvider : AgentToolProvider {
    override fun tools(project: Project): List<AgentTool> = listOf(PhpClassInfoTool(), PhpTypeHierarchyTool())
}

private fun findClasses(project: Project, name: String): Collection<PhpClass> {
    val index = PhpIndex.getInstance(project)
    val fqn = if (name.contains('\\')) "\\" + name.trimStart('\\') else null
    // getAnyByFQN umfasst Klassen, Interfaces und Traits; per Kurzname alle drei Indizes abfragen.
    return if (fqn != null) {
        index.getAnyByFQN(fqn)
    } else {
        index.getClassesByName(name) + index.getInterfacesByName(name) + index.getTraitsByName(name)
    }
}

private fun location(ctx: ToolContext, element: PsiElement): String {
    val vf = element.containingFile?.virtualFile ?: return "?"
    if (!ctx.sandbox.isReadAllowed(vf)) return "extern (${vf.name})"
    val doc = FileDocumentManager.getInstance().getDocument(vf) ?: return ctx.sandbox.relativePath(vf)
    return "${ctx.sandbox.relativePath(vf)}:${ToolSupport.line(doc, element.textOffset)}"
}

private fun kindOf(c: PhpClass) = when {
    c.isInterface -> "interface"
    c.isTrait -> "trait"
    c.isAbstract -> "abstract class"
    c.isFinal -> "final class"
    else -> "class"
}

class PhpClassInfoTool : AgentTool {
    override val name = "php_class_info"
    override val access = ToolAccess.READ
    override val description = """
        PHP: Returns a compact overview of a class/interface/trait by short name or FQN: kind, parent, interfaces, traits,
        constants, properties and method signatures with line numbers. Much cheaper than reading the file.
    """.trimIndent()
    override val inputSchema = schema { string("name", "Class name or fully qualified name, e.g. 'InvoiceService' or 'App\\Service\\InvoiceService'.") }
    override fun describeCall(args: JsonObject) = args.optString("name").orEmpty()

    override suspend fun execute(ctx: ToolContext, args: JsonObject): ToolResult {
        val name = args.reqString("name")
        return smartReadAction(ctx.project) {
            val classes = findClasses(ctx.project, name).distinctBy { it.fqn }
            if (classes.isEmpty()) throw ToolInputException("PHP-Klasse '$name' nicht gefunden. search_symbol nutzen.")
            val sb = StringBuilder()
            for (c in classes.take(3)) {
                sb.append("${kindOf(c)} ${c.fqn}  – ${location(ctx, c)}\n")
                c.superClass?.let { sb.append("  extends ${it.fqn}\n") }
                c.implementedInterfaces.takeIf { it.isNotEmpty() }?.let { sb.append("  implements ${it.joinToString { i -> i.fqn }}\n") }
                c.traits.takeIf { it.isNotEmpty() }?.let { sb.append("  uses ${it.joinToString { t -> t.fqn }}\n") }
                val fields = c.ownFields
                val constants = fields.filter { it.isConstant }
                val properties = fields.filter { !it.isConstant }
                if (constants.isNotEmpty()) sb.append("  constants: ").append(constants.joinToString { it.name }).append('\n')
                if (properties.isNotEmpty()) {
                    sb.append("  properties:\n")
                    properties.forEach { p -> sb.append("    ${p.modifier} \$${p.name}: ${p.declaredType}  (${location(ctx, p)})\n") }
                }
                val methods = c.ownMethods
                if (methods.isNotEmpty()) {
                    sb.append("  methods:\n")
                    methods.forEach { m ->
                        val params = m.parameters.joinToString { p -> "${p.declaredType} \$${p.name}".trim() }
                        sb.append("    ${m.access.toString().lowercase()}${if (m.isStatic) " static" else ""} ${m.name}($params): ${m.declaredType}  (${location(ctx, m)})\n")
                    }
                }
                sb.append('\n')
            }
            if (classes.size > 3) sb.append("(${classes.size - 3} weitere gleichnamige Klassen – FQN angeben)\n")
            ToolResult(ToolSupport.truncate(sb.toString(), ctx.settings.maxToolResultChars), summary = classes.first().fqn)
        }
    }
}

class PhpTypeHierarchyTool : AgentTool {
    override val name = "php_type_hierarchy"
    override val access = ToolAccess.READ
    override val description = "PHP: Shows the type hierarchy of a class/interface: all parents/interfaces upwards and all subclasses/implementations in the project."
    override val inputSchema = schema { string("name", "Class/interface short name or FQN.") }
    override fun describeCall(args: JsonObject) = args.optString("name").orEmpty()

    override suspend fun execute(ctx: ToolContext, args: JsonObject): ToolResult {
        val name = args.reqString("name")
        return smartReadAction(ctx.project) {
            val c = findClasses(ctx.project, name).firstOrNull() ?: throw ToolInputException("PHP-Klasse '$name' nicht gefunden.")
            val sb = StringBuilder("${kindOf(c)} ${c.fqn} – ${location(ctx, c)}\n\nSupertypen:\n")
            var parent = c.superClass
            var depth = 1
            val seen = HashSet<String>()
            while (parent != null && depth < 20 && seen.add(parent.fqn)) {
                sb.append("  ".repeat(depth)).append("extends ${parent.fqn} – ${location(ctx, parent)}\n")
                parent = parent.superClass
                depth++
            }
            c.implementedInterfaces.forEach { sb.append("  implements ${it.fqn} – ${location(ctx, it)}\n") }
            val subs = mutableListOf<PhpClass>()
            PhpIndex.getInstance(ctx.project).processAllSubclasses(c.fqn, com.intellij.util.Processor { sub ->
                if (sub.containingFile?.virtualFile?.let { vf -> ctx.sandbox.isReadAllowed(vf) } == true) subs += sub
                subs.size < 1000
            })
            sb.append("\nUntertypen/Implementierungen im Projekt (${subs.size}):\n")
            subs.sortedBy { it.fqn }.take(150).forEach { sb.append("  ${kindOf(it)} ${it.fqn} – ${location(ctx, it)}\n") }
            ToolResult(ToolSupport.truncate(sb.toString(), ctx.settings.maxToolResultChars), summary = "${subs.size} Untertypen")
        }
    }
}
