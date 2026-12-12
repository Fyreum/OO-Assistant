package oo.assistant.chat

import com.intellij.openapi.application.PathManager
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import java.awt.Color
import java.awt.Image
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.TimeUnit
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageWriteParam
import javax.swing.ImageIcon
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Bildanhänge (Screenshots, Bilddateien) im IDE-System-Verzeichnis des Projekts – wie der Chat-Verlauf nicht im
 * Projekt und nicht roamend. Bilder werden vor dem Speichern auf eine für Vision-Modelle sinnvolle Größe verkleinert
 * und unter dem Hash ihres Inhalts abgelegt; eine Nachricht verweist nur auf diesen Hash ([ImageRef]).
 */
object ImageStore {
    /** Längste Kante: größere Bilder verkleinern die Anbieter ohnehin (Anthropic: 1568 px). */
    const val MAX_EDGE = 1568
    /** ≈ 1,15 Megapixel – darüber steigen Tokens und Latenz ohne Mehrwert. */
    private const val MAX_PIXELS = 1_150_000
    const val MAX_IMAGES_PER_MESSAGE = 10
    /** Eingabedateien, die größer sind, werden gar nicht erst gelesen. */
    private const val MAX_INPUT_BYTES = 30L * 1024 * 1024
    /** Ab dieser Größe wird zusätzlich JPEG versucht (Fotos komprimieren als PNG schlecht). */
    private const val PNG_SOFT_LIMIT = 1_200_000
    /** Unverschlüsselt unter dem 5-MB-Limit (Base64) der Anbieter. */
    private const val MAX_STORED_BYTES = 3_500_000
    private const val PRUNE_MIN_AGE_DAYS = 1L

    val IMAGE_EXTENSIONS = setOf("png", "jpg", "jpeg", "gif", "bmp")

    private val LOG = logger<ImageStore>()
    private val cache = object : LinkedHashMap<String, String>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean = size > 12
    }

    fun isImageFile(name: String): Boolean = name.substringAfterLast('.', "").lowercase() in IMAGE_EXTENSIONS

    /** Bild aus der Zwischenablage o. Ä. speichern. Blockiert (Kodierung) – nicht im EDT aufrufen. */
    fun store(project: Project, image: Image, name: String?): ImageRef = store(project, toBuffered(image), name)

    /** Bilddatei lesen und speichern. Blockiert – nicht im EDT aufrufen. */
    fun storeFile(project: Project, file: Path): ImageRef {
        val size = Files.size(file)
        if (size > MAX_INPUT_BYTES) throw IllegalArgumentException("Datei zu groß (${size / (1024 * 1024)} MB)")
        val image = Files.newInputStream(file).use { ImageIO.read(it) }
            ?: throw IllegalArgumentException("Format nicht unterstützt (PNG, JPEG, GIF oder BMP)")
        return store(project, image, file.fileName.toString())
    }

    fun store(project: Project, image: BufferedImage, name: String?): ImageRef {
        if (image.width <= 0 || image.height <= 0) throw IllegalArgumentException("leeres Bild")
        val scaled = scaleDown(image)
        val (bytes, mime) = encode(scaled)
        if (bytes.size > MAX_STORED_BYTES) throw IllegalArgumentException("Bild ist auch verkleinert zu groß")
        val id = sha256(bytes)
        val target = file(project, id, mime)
        if (!Files.exists(target)) {
            Files.createDirectories(target.parent)
            val tmp = target.resolveSibling(target.fileName.toString() + ".tmp")
            Files.write(tmp, bytes)
            try {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING)
            }
        }
        return ImageRef(id, mime, scaled.width, scaled.height, name?.take(80))
    }

    /** `data:`-URL für die Anfrage; `null`, wenn die Datei fehlt (z. B. manuell gelöscht). */
    fun dataUrl(project: Project, ref: ImageRef): String? {
        synchronized(cache) { cache[ref.id]?.let { return it } }
        val path = file(project, ref.id, ref.mime)
        val bytes = try {
            Files.readAllBytes(path)
        } catch (_: Exception) {
            return null
        }
        val url = "data:${ref.mime};base64," + Base64.getEncoder().encodeToString(bytes)
        synchronized(cache) { cache[ref.id] = url }
        return url
    }

    /** Für die Vorschau in der UI. */
    fun load(project: Project, ref: ImageRef): BufferedImage? = try {
        Files.newInputStream(file(project, ref.id, ref.mime)).use { ImageIO.read(it) }
    } catch (_: Exception) {
        null
    }

    /** Grobe Token-Schätzung (Anthropic: Breite × Höhe / 750, OpenAI liegt in derselben Größenordnung). */
    fun estimateTokens(ref: ImageRef): Int = min(1_600, (ref.width.toLong() * ref.height / 750).toInt()) + 50

    /** Entfernt Bilder, auf die kein Chat mehr verweist – erst nach einem Tag (noch nicht gesendete Anhänge). */
    fun prune(project: Project, referenced: Set<String>) {
        val dir = dir(project)
        if (!Files.isDirectory(dir)) return
        val limit = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(PRUNE_MIN_AGE_DAYS)
        try {
            Files.list(dir).use { it.toList() }.forEach { file ->
                val id = file.fileName.toString().substringBefore('.')
                if (id in referenced) return@forEach
                if (Files.getLastModifiedTime(file).toMillis() < limit) Files.deleteIfExists(file)
            }
        } catch (e: Exception) {
            LOG.info("Bildspeicher konnte nicht aufgeräumt werden: ${e.message}")
        }
    }

    private fun dir(project: Project): Path = Path.of(PathManager.getSystemPath(), "oo-assistant", project.locationHash, "images")

    private fun file(project: Project, id: String, mime: String): Path {
        require(ID.matches(id)) { "ungültige Bild-ID" }
        return dir(project).resolve(id + if (mime == "image/jpeg") ".jpg" else ".png")
    }

    private val ID = Regex("[0-9a-f]{64}")

    private fun toBuffered(image: Image): BufferedImage {
        if (image is BufferedImage) return image
        // Noch nicht geladene Toolkit-Bilder (Zwischenablage) über ImageIcon synchron laden
        val loaded = if (image.getWidth(null) <= 0) ImageIcon(image).image else image
        val w = loaded.getWidth(null)
        val h = loaded.getHeight(null)
        if (w <= 0 || h <= 0) throw IllegalArgumentException("Bild konnte nicht gelesen werden")
        val result = BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB)
        val g = result.createGraphics()
        try {
            g.drawImage(loaded, 0, 0, null)
        } finally {
            g.dispose()
        }
        return result
    }

    /** Zielgröße für [width]×[height] (nie vergrößern). */
    internal fun targetSize(width: Int, height: Int): Pair<Int, Int> {
        val scale = min(1.0, min(MAX_EDGE.toDouble() / max(width, height), sqrt(MAX_PIXELS.toDouble() / (width.toLong() * height))))
        if (scale >= 1.0) return width to height
        return max(1, (width * scale).roundToInt()) to max(1, (height * scale).roundToInt())
    }

    /** Schrittweise halbieren, dann bikubisch auf Zielgröße – bleibt bei Screenshots mit Text gut lesbar. */
    private fun scaleDown(image: BufferedImage): BufferedImage {
        val (tw, th) = targetSize(image.width, image.height)
        if (tw == image.width && th == image.height) return normalized(image)
        var current = normalized(image)
        while (current.width / 2 >= tw * 1.5 && current.height / 2 >= th * 1.5) {
            current = resize(current, current.width / 2, current.height / 2)
        }
        return resize(current, tw, th)
    }

    private fun normalized(image: BufferedImage): BufferedImage =
        if (image.type == BufferedImage.TYPE_INT_ARGB || image.type == BufferedImage.TYPE_INT_RGB) image
        else resize(image, image.width, image.height)

    private fun resize(image: BufferedImage, w: Int, h: Int): BufferedImage {
        val type = if (image.colorModel.hasAlpha()) BufferedImage.TYPE_INT_ARGB else BufferedImage.TYPE_INT_RGB
        val result = BufferedImage(w, h, type)
        val g = result.createGraphics()
        try {
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC)
            g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g.drawImage(image, 0, 0, w, h, null)
        } finally {
            g.dispose()
        }
        return result
    }

    /** PNG (verlustfrei, gut für Screenshots); bei großen Bildern JPEG, wenn das deutlich kleiner ist. */
    private fun encode(image: BufferedImage): Pair<ByteArray, String> {
        val png = ByteArrayOutputStream().also { ImageIO.write(image, "png", it) }.toByteArray()
        if (png.size <= PNG_SOFT_LIMIT) return png to "image/png"
        val jpeg = jpeg(image)
        return if (jpeg != null && jpeg.size < png.size * 0.7) jpeg to "image/jpeg" else png to "image/png"
    }

    private fun jpeg(image: BufferedImage): ByteArray? {
        val writer = ImageIO.getImageWritersByFormatName("jpeg").asSequence().firstOrNull() ?: return null
        val rgb = BufferedImage(image.width, image.height, BufferedImage.TYPE_INT_RGB)
        val g = rgb.createGraphics()
        try {
            g.color = Color.WHITE
            g.fillRect(0, 0, image.width, image.height)
            g.drawImage(image, 0, 0, null)
        } finally {
            g.dispose()
        }
        val out = ByteArrayOutputStream()
        return try {
            ImageIO.createImageOutputStream(out).use { ios ->
                writer.output = ios
                val param = writer.defaultWriteParam.apply {
                    compressionMode = ImageWriteParam.MODE_EXPLICIT
                    compressionQuality = 0.85f
                }
                writer.write(null, IIOImage(rgb, null, null), param)
            }
            out.toByteArray()
        } catch (e: Exception) {
            LOG.info("JPEG-Kodierung fehlgeschlagen: ${e.message}")
            null
        } finally {
            writer.dispose()
        }
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
