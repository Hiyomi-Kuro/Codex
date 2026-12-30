package com.kaori.codex.bridge

import android.util.Base64
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.nio.charset.Charset
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/** Provides recoverable file operations inside Codex app-specific storage. */
object CodexFileStore {
    /** Reads a file inline when it fits the Binder-safe response limit. */
    fun read(context: android.content.Context, args: Map<String, String>): JSONObject {
        val relativePath = pathArgument(args)
        val file = targetFile(context, relativePath)
        requireRegularFile(file)
        requireSize(file)
        val size = file.length()
        val result = JSONObject()
            .put("ok", true)
            .put("path", relativePath)
            .put("size", size)
            .put("sha256", cachedFileSha256(file))
        if (size <= MAX_INLINE_BYTES) {
            result.put("content64", Base64.encodeToString(file.readBytes(), Base64.NO_WRAP))
        } else {
            result
                .put("chunked", true)
                .put("chunkSize", MAX_CHUNK_BYTES)
                .put("maxInlineBytes", MAX_INLINE_BYTES)
        }
        return result
    }

    /** Reads a bounded app-private image for in-memory visual analysis. */
    fun readForAnalysis(context: android.content.Context, relativePath: String): ByteArray {
        val file = targetFile(context, relativePath)
        requireRegularFile(file)
        require(file.length() <= MAX_ANALYSIS_BYTES) {
            "Analysis image exceeds $MAX_ANALYSIS_BYTES bytes"
        }
        return file.readBytes()
    }
    /** Reads one bounded file chunk without placing the complete file in a broadcast result. */
    fun readChunk(context: android.content.Context, args: Map<String, String>): JSONObject {
        val relativePath = pathArgument(args)
        val file = targetFile(context, relativePath)
        requireRegularFile(file)
        require(file.length() <= MAX_CHUNKED_READ_BYTES) { "File exceeds $MAX_CHUNKED_READ_BYTES bytes" }
        val offset = args["offset"]?.toLongOrNull() ?: 0L
        require(offset >= 0L && offset <= file.length()) { "Invalid file chunk offset" }
        val requested = args["length"]?.toIntOrNull() ?: MAX_CHUNK_BYTES
        require(requested in 1..MAX_CHUNK_BYTES) {
            "Chunk length must be between 1 and $MAX_CHUNK_BYTES bytes"
        }
        val count = minOf(requested.toLong(), file.length() - offset).toInt()
        val bytes = ByteArray(count)
        RandomAccessFile(file, "r").use { input ->
            input.seek(offset)
            var position = 0
            while (position < count) {
                val read = input.read(bytes, position, count - position)
                if (read < 0) break
                position += read
            }
        }
        val nextOffset = offset + count
        return JSONObject()
            .put("ok", true)
            .put("path", relativePath)
            .put("offset", offset)
            .put("nextOffset", nextOffset)
            .put("size", file.length())
            .put("eof", nextOffset >= file.length())
            .put("sha256", cachedFileSha256(file))
            .put("content64", Base64.encodeToString(bytes, Base64.NO_WRAP))
    }

    /** Adds a file inline when it fits the Binder-safe response limit. */
    fun write(context: android.content.Context, args: Map<String, String>): JSONObject {
        val relativePath = pathArgument(args)
        val content64 = args["content64"] ?: throw IllegalArgumentException("Missing content64 argument")
        val content = Base64.decode(content64, Base64.DEFAULT)
        require(content.size <= MAX_FILE_BYTES) { "File exceeds $MAX_FILE_BYTES bytes" }
        if (content.size > MAX_INLINE_BYTES) {
            return error("File is larger than the inline Binder-safe limit; use file.write_begin and file.write_chunk")
                .put("requiresChunking", true)
                .put("size", content.size)
                .put("maxInlineBytes", MAX_INLINE_BYTES)
        }
        return writeContent(context, relativePath, content, args["overwrite"] == "true")
    }

    private fun writeContent(
        context: android.content.Context,
        relativePath: String,
        content: ByteArray,
        overwrite: Boolean,
    ): JSONObject {
        val file = targetFile(context, relativePath)
        if (file.exists() && file.isDirectory) {
            throw IllegalArgumentException("Target is a directory: $relativePath")
        }
        if (file.exists() && !overwrite) {
            return error("File exists; set overwrite=true after reviewing the target")
        }

        val backup = if (file.exists()) {
            backupExisting(context, relativePath, file)
        } else {
            null
        }
        val temporary = File(file.parentFile, ".codex-" + UUID.randomUUID() + ".tmp")
        return try {
            temporary.parentFile?.mkdirs()
            FileOutputStream(temporary).use { output -> output.write(content) }
            require(temporary.length() == content.size.toLong()) { "Temporary file verification failed" }
            if (!temporary.renameTo(file)) {
                throw IOException("Unable to replace file: $relativePath")
            }
            JSONObject()
                .put("ok", true)
                .put("path", relativePath)
                .put("size", content.size)
                .put("sha256", sha256(content))
                .put("created", backup == null)
                .put("backup", backupJson(backup))
        } catch (exception: Exception) {
            temporary.delete()
            error((exception.message ?: exception.javaClass.simpleName) + backupSuffix(backup))
        }
    }

    /** Commits a verified chunked upload while preserving the normal backup policy. */
    fun commitUploadedFile(
        context: android.content.Context,
        relativePath: String,
        temporary: File,
        totalSize: Long,
        expectedSha256: String?,
        overwrite: Boolean,
    ): JSONObject {
        require(totalSize in 0..MAX_FILE_BYTES) { "Invalid uploaded file size" }
        requireRegularFile(temporary)
        require(temporary.length() == totalSize) { "Uploaded file is incomplete" }
        val actualSha256 = cachedFileSha256(temporary)
        if (!expectedSha256.isNullOrBlank() && !actualSha256.equals(expectedSha256, ignoreCase = true)) {
            return error("Uploaded file SHA-256 does not match expectedSha256")
                .put("expectedSha256", expectedSha256)
                .put("actualSha256", actualSha256)
        }
        val target = targetFile(context, relativePath)
        if (target.exists() && target.isDirectory) {
            return error("Target is a directory: $relativePath")
        }
        if (target.exists() && !overwrite) {
            return error("File exists; set overwrite=true after reviewing the target")
        }
        val backup = if (target.exists()) {
            backupExisting(context, relativePath, target)
        } else {
            null
        }
        return try {
            if (!temporary.renameTo(target)) {
                throw IOException("Unable to replace file: $relativePath")
            }
            JSONObject()
                .put("ok", true)
                .put("path", relativePath)
                .put("size", totalSize)
                .put("sha256", actualSha256)
                .put("created", backup == null)
                .put("backup", backupJson(backup))
                .put("chunked", true)
        } catch (exception: Exception) {
            error((exception.message ?: exception.javaClass.simpleName) + backupSuffix(backup))
        }
    }


    /** Deletes a file only after creating a verified recoverable backup. */
    fun delete(context: android.content.Context, args: Map<String, String>): JSONObject {
        val relativePath = pathArgument(args)
        val file = targetFile(context, relativePath)
        requireRegularFile(file)
        val backup = backupExisting(context, relativePath, file)
        if (!file.delete()) {
            return error("Unable to delete file; backup retained at ${backup.dataFile}")
        }
        return JSONObject()
            .put("ok", true)
            .put("path", relativePath)
            .put("deleted", true)
            .put("backup", backupJson(backup))
    }

    /** Restores a backed-up file; replacing an existing target requires explicit confirmation. */
    fun restore(context: android.content.Context, args: Map<String, String>): JSONObject {
        val relativePath = pathArgument(args)
        val target = targetFile(context, relativePath)
        val replacing = target.exists()
        if (replacing && args["confirm"] != "true") {
            return error("Restore would replace the current file; set confirm=true")
        }
        val backup = backupPaths(context, relativePath)
        requireRegularFile(backup.dataFile)
        requireSize(backup.dataFile)
        val temporary = File(target.parentFile, ".codex-" + UUID.randomUUID() + ".tmp")
        val displaced = if (replacing) {
            File(target.parentFile, ".codex-" + UUID.randomUUID() + ".current")
        } else {
            null
        }
        var targetDisplaced = false
        return try {
            copyVerified(backup.dataFile, temporary)
            if (displaced != null) {
                if (!target.renameTo(displaced)) {
                    throw IOException("Unable to preserve the current file before restore: $relativePath")
                }
                targetDisplaced = true
            }
            if (!temporary.renameTo(target)) {
                throw IOException("Unable to restore file: $relativePath")
            }
            if (displaced != null && !displaced.delete()) {
                throw IOException("Restored file but could not remove the temporary displaced copy")
            }
            JSONObject()
                .put("ok", true)
                .put("path", relativePath)
                .put("restored", true)
                .put("backup", backupJson(backup))
        } catch (exception: Exception) {
            temporary.delete()
            if (targetDisplaced && !target.exists() && displaced?.exists() == true) {
                displaced.renameTo(target)
            }
            error(exception.message ?: exception.javaClass.simpleName)
        }
    }

    /** Commits a backup removal only after the caller explicitly confirms it. */
    fun commit(context: android.content.Context, args: Map<String, String>): JSONObject {
        if (args["confirm"] != "true") {
            return error("Backup commit requires confirm=true")
        }
        val relativePath = pathArgument(args)
        val backup = backupPaths(context, relativePath)
        requireRegularFile(backup.dataFile)
        if (!backup.metadataFile.delete() && backup.metadataFile.exists()) {
            return error("Unable to remove backup metadata")
        }
        if (!backup.dataFile.delete() && backup.dataFile.exists()) {
            return error("Unable to remove backup data")
        }
        return JSONObject().put("ok", true).put("path", relativePath).put("backupCommitted", true)
    }

    /** Imports one user-selected URI into app-specific storage with the normal backup policy. */
    fun importUri(
        context: android.content.Context,
        uri: android.net.Uri,
        relativePath: String,
        overwrite: Boolean,
    ): JSONObject {
        val target = targetFile(context, relativePath)
        if (target.exists() && !overwrite) {
            return error("File exists; set overwrite=true after reviewing the target")
        }
        val content = try {
            context.contentResolver.openInputStream(uri)?.use(::readLimited)
                ?: return error("Selected URI could not be opened")
        } catch (exception: Exception) {
            return error(exception.message ?: exception.javaClass.simpleName)
        }
        return writeContent(context, relativePath, content, overwrite)
    }

    /** Copies one app-specific file to a user-selected URI and removes partial output on failure. */
    fun exportToUri(
        context: android.content.Context,
        sourcePath: String,
        destination: android.net.Uri,
    ): JSONObject {
        val source = targetFile(context, sourcePath)
        requireRegularFile(source)
        requireSize(source)
        return try {
            val output = context.contentResolver.openOutputStream(destination, "wt")
                ?: return error("Selected destination URI could not be opened")
            val digest = output.use { copyToOutput(source, it) }
            JSONObject()
                .put("ok", true)
                .put("sourcePath", sourcePath)
                .put("size", digest.size)
                .put("sha256", digest.hash)
        } catch (exception: Exception) {
            runCatching { context.contentResolver.delete(destination, null, null) }
            error(exception.message ?: exception.javaClass.simpleName)
        }
    }

    private fun backupExisting(context: android.content.Context, relativePath: String, source: File): Backup {
        val backup = backupPaths(context, relativePath)
        if (backup.dataFile.exists() || backup.metadataFile.exists()) {
            throw IllegalStateException("A backup already exists; restore or commit it before another destructive operation")
        }
        backup.dataFile.parentFile?.mkdirs()
        val digest = copyVerified(source, backup.dataFile)
        val metadata = JSONObject()
            .put("originalPath", relativePath)
            .put("backupPath", backup.dataFile.toString())
            .put("createdAt", System.currentTimeMillis())
            .put("size", digest.size)
            .put("sha256", digest.hash)
        backup.metadataFile.writeText(metadata.toString(), Charsets.UTF_8)
        return backup
    }

    private fun targetFile(context: android.content.Context, relativePath: String): File {
        val root = File(context.filesDir, FILE_DIRECTORY)
        if (!root.exists() && !root.mkdirs()) {
            throw IOException("Unable to create app-specific file directory")
        }
        return containedFile(root, relativePath)
    }

    private fun backupPaths(context: android.content.Context, relativePath: String): Backup {
        val root = File(context.filesDir, BACKUP_DIRECTORY)
        if (!root.exists() && !root.mkdirs()) {
            throw IOException("Unable to create backup directory")
        }
        val data = containedFile(root, "$relativePath.codex-backup")
        val metadata = containedFile(root, "$relativePath.codex-backup.json")
        return Backup(data, metadata)
    }

    private fun containedFile(root: File, relativePath: String): File {
        val normalized = relativePath.replace('\\', '/')
        val parts = normalized.split('/')
        require(normalized.isNotBlank() && parts.none { it.isBlank() || it == "." || it == ".." }) {
            "Invalid relative file path"
        }
        require(!normalized.startsWith('/') && !normalized.contains('\u0000')) {
            "Invalid relative file path"
        }
        val canonicalRoot = root.canonicalFile
        val file = File(root, normalized).canonicalFile
        require(file.path == canonicalRoot.path || file.path.startsWith(canonicalRoot.path + File.separator)) {
            "File path escapes app-specific storage"
        }
        return file
    }

    private fun pathArgument(args: Map<String, String>): String =
        args["path"]?.takeIf { it.isNotBlank() } ?: throw IllegalArgumentException("Missing path argument")

    private fun requireRegularFile(file: File) {
        require(file.exists() && file.isFile) { "File not found: ${file.name}" }
    }

    private fun requireSize(file: File) {
        require(file.length() <= MAX_FILE_BYTES) { "File exceeds $MAX_FILE_BYTES bytes" }
    }

    private fun copyVerified(source: File, destination: File): Digest {
        requireRegularFile(source)
        requireSize(source)
        destination.parentFile?.mkdirs()
        var size = 0L
        FileInputStream(source).use { input ->
            FileOutputStream(destination).use { output ->
                val buffer = ByteArray(BUFFER_SIZE)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    size += count
                    require(size <= MAX_FILE_BYTES) { "File exceeds " + MAX_FILE_BYTES + " bytes" }
                    output.write(buffer, 0, count)
                }
            }
        }
        val digest = Digest(size, cachedFileSha256(destination))
        require(destination.length() == size && digest.hash == cachedFileSha256(source)) {
            "Backup verification failed"
        }
        return digest
    }

    private fun readLimited(input: InputStream): ByteArray {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(BUFFER_SIZE)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            output.write(buffer, 0, count)
            require(output.size() <= MAX_FILE_BYTES) { "File exceeds " + MAX_FILE_BYTES + " bytes" }
        }
        return output.toByteArray()
    }

    private fun copyToOutput(source: File, output: OutputStream): Digest {
        var size = 0L
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(source).use { input ->
            val buffer = ByteArray(BUFFER_SIZE)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                size += count
                require(size <= MAX_FILE_BYTES) { "File exceeds " + MAX_FILE_BYTES + " bytes" }
                digest.update(buffer, 0, count)
                output.write(buffer, 0, count)
            }
        }
        return Digest(size, digest.digest().joinToString("") { "%02x".format(it) })
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun cachedFileSha256(file: File): String {
        val key = file.absolutePath + ":" + file.length() + ":" + file.lastModified()
        synchronized(hashCache) {
            hashCache[key]?.let { return it }
        }
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buffer = ByteArray(BUFFER_SIZE)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        val value = digest.digest().joinToString("") { "%02x".format(it) }
        synchronized(hashCache) {
            if (hashCache.size >= 64) {
                hashCache.keys.firstOrNull()?.let { hashCache.remove(it) }
            }
            hashCache[key] = value
        }
        return value
    }

    private val hashCache = java.util.LinkedHashMap<String, String>()

    private fun backupJson(backup: Backup?): Any =
        backup?.let { JSONObject().put("data", it.dataFile.toString()).put("metadata", it.metadataFile.toString()) }
            ?: JSONObject.NULL

    private fun backupSuffix(backup: Backup?): String =
        backup?.let { "; backup retained at ${it.dataFile}" } ?: ""

    /** Writes generated media (screenshots, recordings) without creating user-document backups. */
    fun writeMedia(
        context: android.content.Context,
        relativePath: String,
        bytes: ByteArray,
        overwrite: Boolean = true,
    ): JSONObject {
        val file = targetFile(context, relativePath)
        if (file.exists() && file.isDirectory) {
            return error("Target is a directory: $relativePath")
        }
        if (file.exists() && !overwrite) {
            return error("File exists; set overwrite=true after reviewing the target")
        }
        file.parentFile?.mkdirs()
        val temporary = File(file.parentFile, ".codex-media-" + UUID.randomUUID() + ".tmp")
        return try {
            FileOutputStream(temporary).use { it.write(bytes) }
            require(temporary.length() == bytes.size.toLong()) { "Temporary media file verification failed" }
            if (file.exists() && !file.delete()) throw IOException("Unable to replace media file")
            if (!temporary.renameTo(file)) throw IOException("Unable to commit media file")
            JSONObject()
                .put("ok", true)
                .put("path", relativePath)
                .put("size", bytes.size)
                .put("sha256", sha256(bytes))
        } catch (exception: Exception) {
            temporary.delete()
            error(exception.message ?: exception.javaClass.simpleName)
        }
    }

    /** Resolves a contained app-private file for streaming consumers such as app installation. */
    fun fileFor(context: android.content.Context, relativePath: String): File =
        targetFile(context, relativePath)

    /** Reads a bounded app-private file into memory for screen/media helpers. */
    fun readBytes(context: android.content.Context, relativePath: String, maxBytes: Long = MAX_FILE_BYTES.toLong()): ByteArray {
        val file = targetFile(context, relativePath)
        requireRegularFile(file)
        require(file.length() <= maxBytes) { "File exceeds $maxBytes bytes" }
        return file.readBytes()
    }

    /** Lists app-private files with bounded recursion, filtering, sorting and pagination. */
    fun list(context: android.content.Context, args: Map<String, String>): JSONObject {
        val relativeRoot = (args["path"] ?: "").trim().trim('/')
        val root = if (relativeRoot.isEmpty()) File(context.filesDir, FILE_DIRECTORY) else targetFile(context, relativeRoot)
        if (!root.exists()) {
            if (relativeRoot.isEmpty()) {
                root.mkdirs()
            } else {
                return error("Directory not found: ${relativeRoot.ifEmpty { "/" }}")
                    .put("errorCode", "not_found")
            }
        }
        if (!root.isDirectory) {
            return error("Path is not a directory: $relativeRoot").put("errorCode", "invalid_argument")
        }
        val recursive = args["recursive"]?.lowercase()?.toBooleanStrictOrNull() ?: false
        val maxDepth = (args["maxDepth"]?.toIntOrNull() ?: 3).coerceIn(1, 10)
        val limit = (args["limit"]?.toIntOrNull() ?: 100).coerceIn(1, 500)
        val offset = (args["offset"]?.toIntOrNull() ?: 0).coerceAtLeast(0)
        val sort = (args["sort"] ?: "name").lowercase()
        val order = (args["order"] ?: "asc").lowercase()
        val type = (args["type"] ?: "all").lowercase()
        val nameContains = args["nameContains"]?.takeIf { it.isNotBlank() }?.lowercase()
        val nameRegex = args["nameRegex"]?.takeIf { it.isNotBlank() }?.let {
            try {
                Regex(it)
            } catch (exception: Exception) {
                return error("Invalid nameRegex: ${exception.message}").put("errorCode", "invalid_argument")
            }
        }
        val entries = ArrayList<Entry>()
        var scanned = 0
        var scanTruncated = false
        val baseRoot = File(context.filesDir, FILE_DIRECTORY).canonicalFile
        fun visit(directory: File, depth: Int) {
            if (scanTruncated) return
            val children = directory.listFiles()?.sortedBy { it.name } ?: return
            for (child in children) {
                if (scanTruncated) return
                scanned++
                if (scanned > MAX_LIST_SCAN) {
                    scanTruncated = true
                    return
                }
                val relative = child.canonicalFile.relativeTo(baseRoot).path.replace('\\', '/')
                val isDir = child.isDirectory
                val matchesType = when (type) {
                    "file" -> !isDir
                    "dir" -> isDir
                    else -> true
                }
                val matchesName = (nameContains == null || child.name.lowercase().contains(nameContains)) &&
                    (nameRegex == null || nameRegex.containsMatchIn(child.name))
                if (matchesType && matchesName) {
                    entries += Entry(child.name, relative, isDir, if (isDir) 0L else child.length(), child.lastModified())
                }
                if (isDir && recursive && depth < maxDepth) visit(child, depth + 1)
            }
        }
        visit(root, 1)
        val comparator: Comparator<Entry> = when (sort) {
            "size" -> compareBy { it.size }
            "mtime" -> compareBy { it.mtime }
            else -> compareBy { it.name.lowercase() }
        }
        val sorted = if (order == "desc") entries.sortedWith(comparator.reversed()) else entries.sortedWith(comparator)
        val page = sorted.drop(offset).take(limit)
        return JSONObject()
            .put("ok", true)
            .put("path", relativeRoot)
            .put("offset", offset)
            .put("limit", limit)
            .put("count", page.size)
            .put("total", sorted.size)
            .put("truncated", scanTruncated || offset + page.size < sorted.size)
            .put("entries", org.json.JSONArray(page.map { it.toJson() }))
    }

    /** Returns metadata for a file or directory. */
    fun stat(context: android.content.Context, args: Map<String, String>): JSONObject {
        val relativePath = pathArgument(args)
        val file = targetFile(context, relativePath)
        if (!file.exists()) {
            return error("Path not found: $relativePath").put("errorCode", "not_found")
        }
        val result = JSONObject()
            .put("ok", true)
            .put("path", relativePath)
            .put("name", file.name)
            .put("type", if (file.isDirectory) "dir" else "file")
            .put("directory", file.isDirectory)
            .put("size", if (file.isDirectory) 0L else file.length())
            .put("lastModified", file.lastModified())
            .put("readable", file.canRead())
            .put("writable", file.canWrite())
        if (file.isFile) {
            require(file.length() <= MAX_CHUNKED_READ_BYTES) { "File exceeds $MAX_CHUNKED_READ_BYTES bytes" }
            result.put("sha256", cachedFileSha256(file))
        } else {
            result.put("childCount", file.listFiles()?.size ?: 0)
        }
        return result
    }

    /** Checks whether a path exists without throwing for missing files. */
    fun exists(context: android.content.Context, args: Map<String, String>): JSONObject {
        val relativePath = pathArgument(args)
        val file = targetFile(context, relativePath)
        return JSONObject()
            .put("ok", true)
            .put("path", relativePath)
            .put("exists", file.exists())
            .put("type", when {
                file.isDirectory -> "dir"
                file.isFile -> "file"
                else -> JSONObject.NULL
            })
    }

    /** Searches file names under a root with glob/regex/substring filters and bounded depth. */
    fun search(context: android.content.Context, args: Map<String, String>): JSONObject {
        val relativeRoot = (args["path"] ?: "").trim().trim('/')
        val root = if (relativeRoot.isEmpty()) File(context.filesDir, FILE_DIRECTORY) else targetFile(context, relativeRoot)
        if (!root.exists() || !root.isDirectory) {
            return error("Directory not found: ${relativeRoot.ifEmpty { "/" }}").put("errorCode", "not_found")
        }
        val contains = args["nameContains"]?.takeIf { it.isNotBlank() }?.lowercase()
        val glob = args["glob"]?.takeIf { it.isNotBlank() }
        val regexText = args["regex"]?.takeIf { it.isNotBlank() }
        val regex = try {
            if (regexText != null) Regex(regexText) else null
        } catch (exception: Exception) {
            return error("Invalid regex: ${exception.message}").put("errorCode", "invalid_argument")
        }
        val globRegex = glob?.let { globToRegex(it) }
        val type = (args["type"] ?: "all").lowercase()
        val maxDepth = (args["maxDepth"]?.toIntOrNull() ?: 8).coerceIn(1, 12)
        val limit = (args["limit"]?.toIntOrNull() ?: 100).coerceIn(1, 500)
        val offset = (args["offset"]?.toIntOrNull() ?: 0).coerceAtLeast(0)
        val baseRoot = File(context.filesDir, FILE_DIRECTORY).canonicalFile
        val results = ArrayList<Entry>()
        var scanned = 0
        var truncated = false
        fun visit(directory: File, depth: Int) {
            if (truncated) return
            val children = directory.listFiles()?.sortedBy { it.name } ?: return
            for (child in children) {
                if (truncated) return
                scanned++
                if (scanned > MAX_SEARCH_SCAN) {
                    truncated = true
                    return
                }
                val isDir = child.isDirectory
                val matchesType = when (type) {
                    "file" -> !isDir
                    "dir" -> isDir
                    else -> true
                }
                val nameMatches = (contains == null || child.name.lowercase().contains(contains)) &&
                    (globRegex == null || globRegex.matches(child.name)) &&
                    (regex == null || regex.containsMatchIn(child.name))
                if (matchesType && nameMatches) {
                    val relative = child.canonicalFile.relativeTo(baseRoot).path.replace('\\', '/')
                    results += Entry(child.name, relative, isDir, if (isDir) 0L else child.length(), child.lastModified())
                }
                if (isDir && depth < maxDepth) visit(child, depth + 1)
            }
        }
        visit(root, 1)
        val page = results.drop(offset).take(limit)
        return JSONObject()
            .put("ok", true)
            .put("path", relativeRoot)
            .put("offset", offset)
            .put("limit", limit)
            .put("count", page.size)
            .put("total", results.size)
            .put("truncated", truncated || offset + page.size < results.size)
            .put("entries", org.json.JSONArray(page.map { it.toJson() }))
    }

    /** Copies a file within app storage using the normal backup policy for replaced targets. */
    fun copy(context: android.content.Context, args: Map<String, String>): JSONObject {
        val sourcePath = args["source"]?.takeIf { it.isNotBlank() }
            ?: return error("Missing source argument").put("errorCode", "invalid_argument")
        val destinationPath = args["destination"]?.takeIf { it.isNotBlank() }
            ?: return error("Missing destination argument").put("errorCode", "invalid_argument")
        val overwrite = args["overwrite"]?.lowercase()?.toBooleanStrictOrNull() ?: false
        val source = targetFile(context, sourcePath)
        requireRegularFile(source)
        requireSize(source)
        val destination = targetFile(context, destinationPath)
        if (destination.exists() && destination.isDirectory) {
            return error("Target is a directory: $destinationPath")
        }
        if (destination.exists() && !overwrite) {
            return error("File exists; set overwrite=true after reviewing the target")
        }
        val backup = if (destination.exists()) backupExisting(context, destinationPath, destination) else null
        val temporary = File(destination.parentFile, ".codex-" + UUID.randomUUID() + ".tmp")
        return try {
            val digest = copyVerified(source, temporary)
            if (destination.exists() && !destination.delete()) throw IOException("Unable to replace destination")
            if (!temporary.renameTo(destination)) throw IOException("Unable to commit copied file")
            JSONObject()
                .put("ok", true)
                .put("source", sourcePath)
                .put("destination", destinationPath)
                .put("size", digest.size)
                .put("sha256", digest.hash)
                .put("backup", backupJson(backup))
        } catch (exception: Exception) {
            temporary.delete()
            error((exception.message ?: exception.javaClass.simpleName) + backupSuffix(backup))
        }
    }

    /** Moves or renames a file or directory with containment checks and bounded backups. */
    fun move(context: android.content.Context, args: Map<String, String>): JSONObject {
        val sourcePath = args["source"]?.takeIf { it.isNotBlank() }
            ?: return error("Missing source argument").put("errorCode", "invalid_argument")
        val destinationPath = args["destination"]?.takeIf { it.isNotBlank() }
            ?: return error("Missing destination argument").put("errorCode", "invalid_argument")
        val overwrite = args["overwrite"]?.lowercase()?.toBooleanStrictOrNull() ?: false
        val source = targetFile(context, sourcePath)
        if (!source.exists()) return error("Source not found: $sourcePath").put("errorCode", "not_found")
        val destination = targetFile(context, destinationPath)
        if (sourcePath == destinationPath) return error("Source and destination are the same")
        val sourceCanonical = source.canonicalPath
        val destinationCanonical = destination.canonicalPath
        if (source.isDirectory && destinationCanonical.startsWith(sourceCanonical + File.separator)) {
            return error("Cannot move a directory into itself")
        }
        if (destination.exists()) {
            if (!overwrite) return error("Destination exists; set overwrite=true after reviewing the target")
            if (source.isDirectory || destination.isDirectory) {
                return error("Refusing to replace a directory during move")
            }
            val backup = backupExisting(context, destinationPath, destination)
            if (!destination.delete()) return error("Unable to replace destination" + backupSuffix(backup))
        }
        destination.parentFile?.mkdirs()
        if (!source.renameTo(destination)) {
            // Fall back to a verified copy for files across mount points, then delete source with backup.
            if (source.isDirectory) return error("Unable to move directory: $sourcePath")
            val copied = copy(
                context,
                mapOf(
                    "source" to sourcePath,
                    "destination" to destinationPath,
                    "overwrite" to "true",
                ),
            )
            if (!copied.optBoolean("ok")) return copied
            val deleted = delete(context, mapOf("path" to sourcePath))
            if (!deleted.optBoolean("ok")) {
                return error("Copied to destination but could not remove source: " + deleted.optString("error"))
            }
            return JSONObject()
                .put("ok", true)
                .put("source", sourcePath)
                .put("destination", destinationPath)
                .put("moved", true)
                .put("copiedThenDeleted", true)
        }
        return JSONObject()
            .put("ok", true)
            .put("source", sourcePath)
            .put("destination", destinationPath)
            .put("moved", true)
    }

    /** Renames a path within its parent directory. */
    fun rename(context: android.content.Context, args: Map<String, String>): JSONObject {
        val path = pathArgument(args)
        val destination = args["destination"]?.takeIf { it.isNotBlank() }
            ?: args["newName"]?.takeIf { it.isNotBlank() }?.let { name ->
                require(!name.contains('/') && !name.contains('\\')) { "newName must not contain path separators" }
                val parent = path.substringBeforeLast('/', "")
                if (parent.isEmpty()) name else "$parent/$name"
            }
            ?: return error("Missing destination or newName argument").put("errorCode", "invalid_argument")
        return move(context, mapOf("path" to path, "source" to path, "destination" to destination))
    }

    /** Creates a directory inside app storage. */
    fun mkdir(context: android.content.Context, args: Map<String, String>): JSONObject {
        val relativePath = pathArgument(args)
        val createParents = args["createParents"]?.lowercase()?.toBooleanStrictOrNull() ?: true
        val directory = targetFile(context, relativePath)
        if (directory.exists()) {
            return if (directory.isDirectory) {
                JSONObject().put("ok", true).put("path", relativePath).put("created", false).put("directory", true)
            } else {
                error("Path exists and is not a directory: $relativePath")
            }
        }
        val parent = directory.parentFile
        if (!createParents && parent != null && !parent.exists()) {
            return error("Parent directory does not exist: ${parent.name}")
        }
        val created = if (createParents) directory.mkdirs() else directory.mkdir()
        return if (created || directory.isDirectory) {
            JSONObject().put("ok", true).put("path", relativePath).put("created", true).put("directory", true)
        } else {
            error("Unable to create directory: $relativePath")
        }
    }

    /** Streams a hash over a file without loading it into memory. */
    fun hash(context: android.content.Context, args: Map<String, String>): JSONObject {
        val relativePath = pathArgument(args)
        val algorithm = (args["algorithm"] ?: "sha256").lowercase()
        val digestName = when (algorithm) {
            "sha256", "sha-256" -> "SHA-256"
            "sha1", "sha-1" -> "SHA-1"
            "md5" -> "MD5"
            else -> return error("Unsupported hash algorithm: $algorithm").put("errorCode", "invalid_argument")
        }
        val file = targetFile(context, relativePath)
        requireRegularFile(file)
        require(file.length() <= MAX_CHUNKED_READ_BYTES) { "File exceeds $MAX_CHUNKED_READ_BYTES bytes" }
        val digest = MessageDigest.getInstance(digestName)
        FileInputStream(file).use { input ->
            val buffer = ByteArray(BUFFER_SIZE)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return JSONObject()
            .put("ok", true)
            .put("path", relativePath)
            .put("size", file.length())
            .put("algorithm", algorithm)
            .put("hash", digest.digest().joinToString("") { "%02x".format(it) })
    }

    /** Reads bounded text with the requested charset. */
    fun readText(context: android.content.Context, args: Map<String, String>): JSONObject {
        val relativePath = pathArgument(args)
        val encoding = args["encoding"]?.takeIf { it.isNotBlank() } ?: "utf-8"
        val charset = try {
            Charset.forName(encoding)
        } catch (exception: Exception) {
            return error("Unsupported encoding: $encoding").put("errorCode", "invalid_argument")
        }
        val maxBytes = (args["maxBytes"]?.toIntOrNull() ?: 65536).coerceIn(1, 1024 * 1024)
        val file = targetFile(context, relativePath)
        requireRegularFile(file)
        requireSize(file)
        val total = file.length()
        val count = minOf(total, maxBytes.toLong()).toInt()
        val bytes = ByteArray(count)
        FileInputStream(file).use { input ->
            var readTotal = 0
            while (readTotal < count) {
                val read = input.read(bytes, readTotal, count - readTotal)
                if (read < 0) break
                readTotal += read
            }
        }
        return JSONObject()
            .put("ok", true)
            .put("path", relativePath)
            .put("encoding", charset.name())
            .put("size", total)
            .put("bytesRead", count)
            .put("truncated", total > count)
            .put("text", String(bytes, 0, count, charset))
    }

    /** Writes encoded text via the normal atomic backup policy. */
    fun writeText(context: android.content.Context, args: Map<String, String>): JSONObject {
        val relativePath = pathArgument(args)
        val text = args["text"] ?: ""
        val encoding = args["encoding"]?.takeIf { it.isNotBlank() } ?: "utf-8"
        val charset = try {
            Charset.forName(encoding)
        } catch (exception: Exception) {
            return error("Unsupported encoding: $encoding").put("errorCode", "invalid_argument")
        }
        val append = args["append"]?.lowercase()?.toBooleanStrictOrNull() ?: false
        val overwrite = args["overwrite"]?.lowercase()?.toBooleanStrictOrNull() ?: false
        val encoded = text.toByteArray(charset)
        val content = if (append) {
            val existingFile = targetFile(context, relativePath)
            if (existingFile.exists() && !overwrite) {
                return error("Appending to an existing file requires overwrite=true")
            }
            val existing = if (existingFile.exists()) existingFile.readBytes() else ByteArray(0)
            existing + encoded
        } else {
            encoded
        }
        require(content.size <= MAX_FILE_BYTES) { "File exceeds $MAX_FILE_BYTES bytes" }
        return writeContent(context, relativePath, content, overwrite).put("encoding", charset.name())
    }

    /** Compresses a file or directory into a bounded ZIP archive with path containment. */
    fun compress(context: android.content.Context, args: Map<String, String>): JSONObject {
        val sourcePath = args["source"]?.takeIf { it.isNotBlank() }
            ?: return error("Missing source argument").put("errorCode", "invalid_argument")
        val format = (args["format"] ?: "zip").lowercase()
        if (format != "zip") return error("Unsupported archive format: $format")
        val overwrite = args["overwrite"]?.lowercase()?.toBooleanStrictOrNull()
            ?: (args["overwrite"] == "true")
        val source = targetFile(context, sourcePath)
        if (!source.exists()) return error("Source not found: $sourcePath").put("errorCode", "not_found")
        val destinationPath = args["destination"]?.takeIf { it.isNotBlank() }
            ?: ("$sourcePath.zip")
        val destination = targetFile(context, destinationPath)
        if (destination.exists() && !overwrite) {
            return error("Destination exists; set overwrite=true after reviewing the target")
        }
        if (source.isFile && source.canonicalPath == destination.canonicalPath) {
            return error("Source and destination must differ")
        }
        if (source.isDirectory && destination.canonicalPath.startsWith(source.canonicalPath + File.separator)) {
            return error("Destination cannot be inside the compressed directory")
        }
        val backup = if (destination.exists()) backupExisting(context, destinationPath, destination) else null
        destination.parentFile?.mkdirs()
        val temporary = File(destination.parentFile, ".codex-" + UUID.randomUUID() + ".zip.tmp")
        var entryCount = 0
        var totalBytes = 0L
        return try {
            FileOutputStream(temporary).use { fileOutput ->
                ZipOutputStream(fileOutput).use { zip ->
                    fun addFile(file: File, entryName: String) {
                        entryCount++
                        require(entryCount <= MAX_ARCHIVE_ENTRIES) { "Archive exceeds $MAX_ARCHIVE_ENTRIES entries" }
                        val data = file.readBytes()
                        totalBytes += data.size
                        require(totalBytes <= MAX_ARCHIVE_BYTES) { "Archive content exceeds $MAX_ARCHIVE_BYTES bytes" }
                        zip.putNextEntry(ZipEntry(entryName))
                        zip.write(data)
                        zip.closeEntry()
                    }
                    if (source.isFile) {
                        addFile(source, source.name)
                    } else {
                        val rootCanonical = source.canonicalFile
                        fun visit(directory: File, prefix: String) {
                            val children = directory.listFiles()?.sortedBy { it.name } ?: return
                            for (child in children) {
                                if (child.canonicalPath == destination.canonicalPath) continue
                                val entryName = if (prefix.isEmpty()) child.name else "$prefix/${child.name}"
                                if (child.isDirectory) {
                                    entryCount++
                                    require(entryCount <= MAX_ARCHIVE_ENTRIES) { "Archive exceeds $MAX_ARCHIVE_ENTRIES entries" }
                                    zip.putNextEntry(ZipEntry("$entryName/"))
                                    zip.closeEntry()
                                    visit(child, entryName)
                                } else if (child.canonicalPath.startsWith(rootCanonical.path)) {
                                    addFile(child, entryName)
                                }
                            }
                        }
                        visit(source, "")
                    }
                }
            }
            if (destination.exists() && !destination.delete()) throw IOException("Unable to replace archive")
            if (!temporary.renameTo(destination)) throw IOException("Unable to commit archive")
            val data = destination.readBytes()
            JSONObject()
                .put("ok", true)
                .put("source", sourcePath)
                .put("destination", destinationPath)
                .put("format", "zip")
                .put("entries", entryCount)
                .put("size", data.size)
                .put("sha256", sha256(data))
                .put("backup", backupJson(backup))
        } catch (exception: Exception) {
            temporary.delete()
            error((exception.message ?: exception.javaClass.simpleName) + backupSuffix(backup))
        }
    }

    /** Safely extracts a ZIP archive with entry, size and path traversal limits. */
    fun extract(context: android.content.Context, args: Map<String, String>): JSONObject {
        val archivePath = args["archive"]?.takeIf { it.isNotBlank() }
            ?: return error("Missing archive argument").put("errorCode", "invalid_argument")
        val destinationRootPath = args["destination"]?.takeIf { it.isNotBlank() }
            ?: return error("Missing destination argument").put("errorCode", "invalid_argument")
        val overwrite = args["overwrite"]?.lowercase()?.toBooleanStrictOrNull() ?: false
        val maxEntries = (args["maxEntries"]?.toIntOrNull() ?: 500).coerceIn(1, 2000)
        val maxBytes = (args["maxBytes"]?.toLongOrNull() ?: MAX_FILE_BYTES.toLong()).coerceIn(1L, MAX_FILE_BYTES.toLong())
        val archive = targetFile(context, archivePath)
        requireRegularFile(archive)
        requireSize(archive)
        val destinationRoot = targetFile(context, destinationRootPath)
        if (destinationRoot.exists() && !destinationRoot.isDirectory) {
            return error("Destination is not a directory: $destinationRootPath")
        }
        destinationRoot.mkdirs()
        val extracted = org.json.JSONArray()
        var entryCount = 0
        var totalBytes = 0L
        try {
            ZipInputStream(FileInputStream(archive)).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    entryCount++
                    if (entryCount > maxEntries) {
                        return error("Archive exceeds $maxEntries entries").put("extracted", extracted)
                    }
                    val name = entry.name.replace('\\', '/')
                    require(name.isNotBlank() && !name.startsWith('/') && !name.contains('\u0000')) {
                        "Unsafe archive entry: ${entry.name}"
                    }
                    val segments = name.split('/').filter { it.isNotEmpty() }
                    require(segments.isNotEmpty() && segments.none { it == "." || it == ".." }) {
                        "Unsafe archive entry: ${entry.name}"
                    }
                    val targetRelative = destinationRootPath.trim('/') + "/" + segments.joinToString("/")
                    val target = targetFile(context, targetRelative)
                    if (entry.isDirectory) {
                        target.mkdirs()
                        zip.closeEntry()
                        continue
                    }
                    val output = ByteArrayOutputStream()
                    val buffer = ByteArray(BUFFER_SIZE)
                    while (true) {
                        val read = zip.read(buffer)
                        if (read < 0) break
                        totalBytes += read
                        if (totalBytes > maxBytes) {
                            return error("Extracted content exceeds $maxBytes bytes").put("extracted", extracted)
                        }
                        output.write(buffer, 0, read)
                    }
                    if (target.exists() && !overwrite) {
                        return error("Extraction target exists: $targetRelative").put("extracted", extracted)
                    }
                    val written = writeContent(context, targetRelative, output.toByteArray(), overwrite)
                    if (!written.optBoolean("ok")) return written.put("extracted", extracted)
                    extracted.put(JSONObject().put("path", targetRelative).put("size", written.optLong("size")))
                    zip.closeEntry()
                }
            }
        } catch (exception: Exception) {
            return error(exception.message ?: exception.javaClass.simpleName).put("extracted", extracted)
        }
        return JSONObject()
            .put("ok", true)
            .put("archive", archivePath)
            .put("destination", destinationRootPath)
            .put("entries", entryCount)
            .put("bytes", totalBytes)
            .put("files", extracted)
    }

    private fun globToRegex(glob: String): Regex {
        val builder = StringBuilder("^")
        for (c in glob) {
            when (c) {
                '*' -> builder.append(".*")
                '?' -> builder.append('.')
                '.', '\\', '+', '(', ')', '[', ']', '{', '}', '^', '$', '|' -> builder.append('\\').append(c)
                else -> builder.append(c)
            }
        }
        builder.append('$')
        return Regex(builder.toString())
    }

    private data class Entry(
        val name: String,
        val path: String,
        val directory: Boolean,
        val size: Long,
        val mtime: Long,
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("name", name)
            .put("path", path)
            .put("type", if (directory) "dir" else "file")
            .put("size", size)
            .put("lastModified", mtime)
    }

    private fun error(message: String): JSONObject = JSONObject().put("ok", false).put("error", message)

    private data class Backup(val dataFile: File, val metadataFile: File)
    private data class Digest(val size: Long, val hash: String)

    private const val FILE_DIRECTORY = "codex-files"
    private const val BACKUP_DIRECTORY = "codex-backups"
    internal const val MAX_FILE_BYTES = 64L * 1024 * 1024
    internal const val MAX_CHUNKED_READ_BYTES = 256L * 1024 * 1024
    internal const val MAX_CHUNK_BYTES = 32 * 1024
    private const val MAX_INLINE_BYTES = 32 * 1024
    private const val MAX_ANALYSIS_BYTES = 512 * 1024
    private const val BUFFER_SIZE = 8192
    private const val MAX_LIST_SCAN = 5000
    private const val MAX_SEARCH_SCAN = 10000
    private const val MAX_ARCHIVE_ENTRIES = 500
    private const val MAX_ARCHIVE_BYTES = 8L * 1024 * 1024
}
