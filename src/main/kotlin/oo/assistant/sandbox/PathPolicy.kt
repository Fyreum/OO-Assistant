package oo.assistant.sandbox

import java.io.IOException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.LinkOption
import java.nio.file.Path

class AccessDeniedException(message: String) : RuntimeException(message)

/**
 * Reine (IDE-unabhängige) Zugriffsrichtlinie: Jeder Pfad muss nach Normalisierung und
 * Auflösung von Symlinks/Junctions unterhalb des Projekt-Roots liegen und darf nicht
 * auf der Deny-List stehen.
 */
class PathPolicy(
    root: Path,
    private val denyRead: GlobRules,
    private val denyWrite: GlobRules,
) {
    val root: Path = root.toAbsolutePath().normalize()
    private val realRoot: Path = try {
        this.root.toRealPath()
    } catch (_: IOException) {
        this.root
    }

    /** Löst einen vom Modell gelieferten Pfad auf und prüft Lage + Leserecht. */
    fun resolveForRead(input: String): Path {
        val path = resolveInsideRoot(input)
        val rel = relative(path)
        if (rel.isNotEmpty() && denyRead.matches(rel, Files.isDirectory(path))) {
            throw AccessDeniedException("Zugriff verweigert: '$rel' ist durch die Deny-List gesperrt.")
        }
        return path
    }

    fun resolveForWrite(input: String): Path {
        val path = resolveForRead(input)
        val rel = relative(path)
        if (rel.isEmpty()) throw AccessDeniedException("Der Projekt-Root selbst kann nicht beschrieben werden.")
        if (denyWrite.matches(rel, Files.isDirectory(path))) {
            throw AccessDeniedException("Schreibzugriff verweigert: '$rel' ist schreibgeschützt (Write-Deny-List).")
        }
        return path
    }

    /** Für Filterung von Such-/Listenergebnissen. */
    fun isReadAllowed(path: Path, isDirectory: Boolean = false): Boolean {
        val normalized = path.toAbsolutePath().normalize()
        if (!normalized.startsWith(root)) return false
        val rel = relative(normalized)
        return rel.isEmpty() || !denyRead.matches(rel, isDirectory)
    }

    fun isReadAllowedRelative(rel: String, isDirectory: Boolean = false): Boolean =
        rel.isEmpty() || !denyRead.matches(rel, isDirectory)

    fun relative(path: Path): String {
        val normalized = path.toAbsolutePath().normalize()
        if (!normalized.startsWith(root)) return normalized.toString().replace('\\', '/')
        return root.relativize(normalized).toString().replace('\\', '/')
    }

    private fun resolveInsideRoot(rawInput: String): Path {
        val input = rawInput.trim().removePrefix("./").ifEmpty { "." }
        if (input.startsWith("\\\\") || input.startsWith("//")) {
            throw AccessDeniedException("UNC-/Netzwerkpfade sind nicht erlaubt.")
        }
        val candidate: Path = try {
            val p = Path.of(input)
            if (p.isAbsolute) p else root.resolve(input)
        } catch (e: InvalidPathException) {
            throw AccessDeniedException("Ungültiger Pfad: ${e.reason}")
        }
        val normalized = candidate.toAbsolutePath().normalize()
        if (!normalized.startsWith(root)) {
            throw AccessDeniedException("Zugriff verweigert: Pfad liegt außerhalb des Projektordners.")
        }
        val rel = root.relativize(normalized)
        for (segment in rel) {
            checkSegment(segment.toString())
        }
        // Symlinks / Junctions: nächster existierender Vorfahr muss real im Root liegen.
        var existing: Path? = normalized
        while (existing != null && !Files.exists(existing, LinkOption.NOFOLLOW_LINKS)) existing = existing.parent
        if (existing != null) {
            val real = try {
                existing.toRealPath()
            } catch (_: IOException) {
                existing
            }
            if (!real.startsWith(realRoot)) {
                throw AccessDeniedException("Zugriff verweigert: Pfad verweist (Symlink/Junction) aus dem Projektordner heraus.")
            }
            // Deny-List auch gegen den realen Pfad prüfen (8.3-Kurznamen, Groß-/Kleinschreibung).
            if (real != existing) {
                val realRel = realRoot.relativize(real).toString().replace('\\', '/')
                if (realRel.isNotEmpty() && denyRead.matches(realRel, Files.isDirectory(real))) {
                    throw AccessDeniedException("Zugriff verweigert: '$realRel' ist durch die Deny-List gesperrt.")
                }
            }
        }
        return normalized
    }

    private fun checkSegment(segment: String) {
        if (segment.isEmpty()) return
        if (segment.contains(':')) throw AccessDeniedException("Alternate Data Streams / Laufwerksangaben in Pfadsegmenten sind nicht erlaubt.")
        if (segment.endsWith('.') || segment.endsWith(' ')) {
            throw AccessDeniedException("Pfadsegmente dürfen nicht mit Punkt oder Leerzeichen enden: '$segment'")
        }
        val base = segment.substringBefore('.').uppercase()
        if (base in RESERVED_NAMES) throw AccessDeniedException("Reservierter Windows-Gerätename: '$segment'")
        if (segment.any { it.code < 32 || it in "<>\"|?*" }) {
            throw AccessDeniedException("Ungültige Zeichen im Pfad: '$segment'")
        }
    }

    companion object {
        private val RESERVED_NAMES: Set<String> = buildSet {
            addAll(listOf("CON", "PRN", "AUX", "NUL", "CONIN$", "CONOUT$"))
            for (i in 0..9) {
                add("COM$i"); add("LPT$i")
            }
        }
    }
}
