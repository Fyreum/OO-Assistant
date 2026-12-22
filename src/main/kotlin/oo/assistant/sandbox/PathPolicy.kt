package oo.assistant.sandbox

import java.io.IOException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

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

    /** Cache Ordner → realer Pfad (Symlinks/Junctions aufgelöst) für [isReadAllowed]. */
    private val realDirCache = ConcurrentHashMap<Path, Path>()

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
        // Auch das tatsächliche Ziel prüfen: `GIT~1/hooks` (8.3-Kurzname) oder eine Junction im Projekt meinen `.git/hooks`.
        val realRel = realRelative(path)
        if (rel.isEmpty() || realRel.isEmpty()) throw AccessDeniedException("Der Projekt-Root selbst kann nicht beschrieben werden.")
        val isDirectory = Files.isDirectory(path)
        for (candidate in setOf(rel, realRel)) {
            if (denyWrite.matches(candidate, isDirectory)) {
                throw AccessDeniedException("Schreibzugriff verweigert: '$candidate' ist schreibgeschützt (Write-Deny-List).")
            }
        }
        return path
    }

    /**
     * Pfad des tatsächlichen Ziels relativ zum Root: 8.3-Kurznamen, Symlinks und Junctions sind aufgelöst, noch nicht
     * existierende Segmente angehängt. Wirft [AccessDeniedException], wenn das Ziel außerhalb des Projekts liegt.
     */
    fun realRelative(path: Path): String {
        val real = realTarget(path.toAbsolutePath().normalize())
        if (!real.startsWith(realRoot)) {
            throw AccessDeniedException("Zugriff verweigert: Pfad verweist (Symlink/Junction) aus dem Projektordner heraus.")
        }
        return realRoot.relativize(real).toString().replace('\\', '/')
    }

    /**
     * Für Filterung von Such-/Listenergebnissen (wird pro Treffer aufgerufen, daher mit Cache).
     * Prüft den normalisierten und – wegen Symlinks/Junctions, z. B. Composer-Path-Repositories –
     * auch den realen Pfad: Er muss unterhalb des realen Roots liegen und darf nicht gesperrt sein.
     */
    fun isReadAllowed(path: Path, isDirectory: Boolean = false): Boolean {
        val normalized = path.toAbsolutePath().normalize()
        if (!normalized.startsWith(root)) return false
        val rel = relative(normalized)
        if (rel.isEmpty()) return true
        if (denyRead.matches(rel, isDirectory)) return false
        val real = if (!isDirectory && Files.isSymbolicLink(normalized)) {
            // Nicht auswertbarer Symlink: sicherheitshalber gesperrt.
            realOfLink(normalized) ?: return false
        } else {
            // Nicht existierend / nicht ermittelbar: Ergebnis der normalisierten Prüfung gilt.
            realPathOf(normalized, isDirectory) ?: return true
        }
        if (!real.startsWith(realRoot)) return false
        val realRel = realRoot.relativize(real).toString().replace('\\', '/')
        return realRel.isEmpty() || realRel == rel || !denyRead.matches(realRel, isDirectory)
    }

    /** true, wenn der (normalisierte) Pfad im Projektordner liegt – ohne Deny-Prüfung. */
    fun isInsideRoot(path: Path): Boolean = path.toAbsolutePath().normalize().startsWith(root)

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
        // Symlinks / Junctions: das tatsächliche Ziel muss im Root liegen; Deny-List auch dagegen prüfen (8.3-Kurznamen).
        val realRel = realRelative(normalized)
        if (realRel.isNotEmpty() && denyRead.matches(realRel, Files.isDirectory(normalized))) {
            throw AccessDeniedException("Zugriff verweigert: '$realRel' ist durch die Deny-List gesperrt.")
        }
        return normalized
    }

    /** Nächster existierender Vorfahr von [normalized] aufgelöst, plus die noch nicht existierenden Segmente. */
    private fun realTarget(normalized: Path): Path {
        var existing: Path? = normalized
        while (existing != null && !Files.exists(existing, LinkOption.NOFOLLOW_LINKS)) existing = existing.parent
        if (existing == null) return normalized
        val real = try {
            existing.toRealPath()
        } catch (_: IOException) {
            // Verwaister Symlink: Ziel aus dem Link-Text
            if (Files.isSymbolicLink(existing)) realOfLink(existing) ?: existing else existing
        }
        return real.resolve(existing.relativize(normalized)).normalize()
    }

    /**
     * Realer Pfad zu [normalized] (liegt bereits unter [root]). Für Dateien wird der (gecachte) reale
     * Elternordner genommen und der Dateiname angehängt; Ordner (auch Junctions) werden selbst aufgelöst.
     * null = nicht ermittelbar (dann gilt das Ergebnis der normalisierten Prüfung).
     */
    private fun realPathOf(normalized: Path, isDirectory: Boolean): Path? {
        if (isDirectory) return realDirectory(normalized)
        val parent = normalized.parent ?: return null
        val fileName = normalized.fileName ?: return null
        return realDirectory(parent)?.resolve(fileName)
    }

    /**
     * Symlink auf eine Datei: Ziel auflösen; ist das Ziel nicht erreichbar (z. B. verwaister Link),
     * den Link-Text relativ zum realen Elternordner auswerten. null = nicht auswertbar.
     */
    private fun realOfLink(link: Path): Path? = try {
        link.toRealPath()
    } catch (_: IOException) {
        try {
            val target = Files.readSymbolicLink(link)
            val base = link.parent?.let { realDirectory(it) }
            base?.resolve(target)?.normalize()
        } catch (_: Exception) {
            null
        }
    } catch (_: SecurityException) {
        null
    }

    private fun realDirectory(dir: Path): Path? {
        if (dir == root) return realRoot
        realDirCache[dir]?.let { return it }
        val real = try {
            dir.toRealPath()
        } catch (_: NoSuchFileException) {
            // Existiert (noch) nicht: realen Vorfahren nehmen und Namen anhängen, nicht cachen.
            val parent = dir.parent ?: return null
            val name = dir.fileName ?: return null
            return if (parent.startsWith(root)) realDirectory(parent)?.resolve(name) else null
        } catch (_: IOException) {
            return null
        } catch (_: SecurityException) {
            return null
        }
        if (realDirCache.size >= REAL_DIR_CACHE_LIMIT) realDirCache.clear()
        realDirCache[dir] = real
        return real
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
        private const val REAL_DIR_CACHE_LIMIT = 4096

        private val RESERVED_NAMES: Set<String> = buildSet {
            addAll(listOf("CON", "PRN", "AUX", "NUL", "CONIN$", "CONOUT$"))
            for (i in 0..9) {
                add("COM$i"); add("LPT$i")
            }
        }
    }
}
