package org.jetbrains.bio.qfarm.mcp.store

import java.io.InputStream
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.fileSize
import kotlin.io.path.isDirectory
import kotlin.io.path.relativeTo

/**
 * The object store: a plain directory tree under `STORAGE_DIR` laid out as in §6 of the build spec.
 *
 * ```
 * /data/uploads/<upload_uuid>/          data.csv   profile.json
 * /data/results/<search_uuid>/          run/ ...   archive.zip   run_meta.json
 * /data/validations/<validation_uuid>/  run/ ...   archive.zip   run_meta.json
 * /data/jobs/<job_uuid>/                working directory of a running job
 * ```
 */
class Storage(val root: Path) {

    init {
        listOf("uploads", "results", "validations", "jobs").forEach {
            root.resolve(it).createDirectories()
        }
    }

    fun uploadDir(uuid: String): Path = root.resolve("uploads").resolve(uuid)
    fun resultDir(uuid: String): Path = root.resolve("results").resolve(uuid)
    fun validationDir(uuid: String): Path = root.resolve("validations").resolve(uuid)
    fun jobDir(uuid: String): Path = root.resolve("jobs").resolve(uuid)

    fun uploadCsv(uuid: String): Path = uploadDir(uuid).resolve("data.csv")
    fun uploadProfile(uuid: String): Path = uploadDir(uuid).resolve("profile.json")

    /** Streams [input] to disk, capping at [maxBytes]; returns the number of bytes written. */
    fun writeStream(target: Path, input: InputStream, maxBytes: Long): Long {
        target.parent.createDirectories()
        var total = 0L
        Files.newOutputStream(target).use { out ->
            val buf = ByteArray(1 shl 16)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                total += n
                if (total > maxBytes) {
                    out.close()
                    Files.deleteIfExists(target)
                    throw PayloadTooLargeException(maxBytes)
                }
                out.write(buf, 0, n)
            }
        }
        return total
    }

    fun writeText(target: Path, text: String) {
        target.parent.createDirectories()
        Files.writeString(target, text)
    }

    fun copyInto(source: Path, target: Path) {
        target.parent.createDirectories()
        Files.copy(source, target, StandardCopyOption.REPLACE_EXISTING)
    }

    /** Recursively deletes [dir] if it exists. Never throws for a missing directory. */
    fun deleteRecursively(dir: Path) {
        if (!dir.exists()) return
        Files.walkFileTree(
            dir,
            object : SimpleFileVisitor<Path>() {
                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    Files.deleteIfExists(file)
                    return FileVisitResult.CONTINUE
                }

                override fun postVisitDirectory(dir: Path, exc: java.io.IOException?): FileVisitResult {
                    Files.deleteIfExists(dir)
                    return FileVisitResult.CONTINUE
                }
            },
        )
    }

    companion object {
        /**
         * Zips [sourceDir] into [target], storing paths relative to [sourceDir] itself so the archive
         * has a flat top level (`final_rules_summary.txt`, `front_plots/...`).
         */
        fun zipDirectory(sourceDir: Path, target: Path): List<String> {
            target.parent.createDirectories()
            val entries = mutableListOf<String>()
            ZipOutputStream(Files.newOutputStream(target)).use { zip ->
                zip.setLevel(Deflater.BEST_SPEED)
                Files.walk(sourceDir).use { stream ->
                    stream.sorted().forEach { path ->
                        if (path == sourceDir) return@forEach
                        val rel = path.relativeTo(sourceDir).toString().replace('\\', '/')
                        if (path.isDirectory()) {
                            zip.putNextEntry(ZipEntry("$rel/"))
                            zip.closeEntry()
                            entries += "$rel/"
                        } else {
                            zip.putNextEntry(ZipEntry(rel))
                            Files.newInputStream(path).use { it.copyTo(zip) }
                            zip.closeEntry()
                            entries += rel
                        }
                    }
                }
            }
            return entries
        }

        fun sha256(path: Path): String {
            val digest = MessageDigest.getInstance("SHA-256")
            DigestInputStream(Files.newInputStream(path), digest).use { stream ->
                val buf = ByteArray(1 shl 16)
                while (stream.read(buf) >= 0) { /* consume */ }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }

        fun sizeOf(path: Path): Long = if (path.exists()) path.fileSize() else 0L

        /**
         * The archive's top-level listing: files at the root plus one entry per directory
         * (`front_plots/`), which is what the tool result advertises to clients.
         */
        fun topLevelListing(entries: List<String>): List<String> = entries
            .map { it.substringBefore('/') + if (it.contains('/')) "/" else "" }
            .distinct()
            .sorted()
    }
}

class PayloadTooLargeException(val maxBytes: Long) :
    RuntimeException("Upload exceeds the maximum size of $maxBytes bytes")
