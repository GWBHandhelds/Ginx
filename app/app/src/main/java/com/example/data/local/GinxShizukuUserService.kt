package com.example.data.local

import android.system.Os
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream

class GinxShizukuUserService : IGinxShizukuService.Stub() {

    override fun testAndroidData(): String {
        val directory = File("/storage/emulated/0/Android/data")
        val uid = runCatching { Os.getuid() }.getOrDefault(-1)

        return try {
            if (!directory.exists()) {
                return "Shizuku UID: $uid\nAndroid/data does not exist at the expected path."
            }

            if (!directory.isDirectory) {
                return "Shizuku UID: $uid\nAndroid/data exists, but is not a directory."
            }

            val folders = directory.listFiles()
                ?: return "Shizuku UID: $uid\nAndroid/data exists, but Shizuku could not list its contents."

            val examples = folders
                .asSequence()
                .filter { it.isDirectory }
                .take(8)
                .map { it.name }
                .toList()

            buildString {
                appendLine("Shizuku UID: $uid")
                appendLine("Android/data: access successful")
                appendLine("Folders found: ${folders.count { it.isDirectory }}")
                append("Examples: ")
                append(examples.joinToString().ifBlank { "No folders found" })
            }
        } catch (error: Throwable) {
            "Shizuku UID: $uid\nAndroid/data test failed: ${error.message ?: error.javaClass.simpleName}"
        }
    }

    override fun scanFolder(absolutePath: String): String {
        val root = File("/storage/emulated/0/Android")
        return try {
            val target = File(absolutePath).canonicalFile
            val allowedRoot = root.canonicalFile
            val dataRoot = File(allowedRoot, "data").path
            val obbRoot = File(allowedRoot, "obb").path
            val isAllowedAndroidFolder = target.path.startsWith(dataRoot + File.separator) ||
                target.path.startsWith(obbRoot + File.separator)
            if (!target.path.startsWith(allowedRoot.path + File.separator) || !isAllowedAndroidFolder) {
                return "[]"
            }
            if (!target.exists() || !target.isDirectory) return "[]"

            val output = JSONArray()
            fun walk(directory: File, depth: Int) {
                if (depth > 10 || output.length() >= 500) return
                val children = directory.listFiles()?.sortedBy { it.name } ?: return
                for (child in children) {
                    if (output.length() >= 500) break
                    if (child.isDirectory) {
                        val lower = child.name.lowercase()
                        if (!child.name.startsWith(".") &&
                            lower !in setOf("cache", "code_cache", "image_cache", "video_cache", "shader_cache", "oat", "lib", ".trash")
                        ) {
                            walk(child, depth + 1)
                        }
                    } else if (child.isFile) {
                        output.put(JSONObject().apply {
                            put("path", child.canonicalPath)
                            put("name", child.name)
                            put("size", child.length())
                            put("modified", child.lastModified())
                        })
                    }
                }
            }
            walk(target, 0)
            output.toString()
        } catch (error: Throwable) {
            throw IllegalStateException(error.message ?: error.javaClass.simpleName, error)
        }
    }

    override fun readFile(absolutePath: String): ByteArray {
        val allowedRoot = File("/storage/emulated/0/Android").canonicalFile
        val file = File(absolutePath).canonicalFile
        val dataRoot = File(allowedRoot, "data").path
        val obbRoot = File(allowedRoot, "obb").path
        val isAllowedAndroidFile = file.path.startsWith(dataRoot + File.separator) ||
            file.path.startsWith(obbRoot + File.separator)
        if (!file.path.startsWith(allowedRoot.path + File.separator) || !isAllowedAndroidFile) {
            throw SecurityException("Shizuku file path is outside Android/data or Android/obb.")
        }
        if (!file.isFile) throw IllegalArgumentException("Save file no longer exists.")
        if (file.length() > 10L * 1024L * 1024L) {
            throw IllegalArgumentException("Save file exceeds 10 MB cloud sync limit.")
        }
        val output = ByteArrayOutputStream()
        FileInputStream(file).use { input ->
            val buffer = ByteArray(16 * 1024)
            var total = 0
            while (true) {
                val count = input.read(buffer)
                if (count == -1) break
                total += count
                if (total > 10 * 1024 * 1024) {
                    throw IllegalArgumentException("Save file exceeds 10 MB cloud sync limit.")
                }
                output.write(buffer, 0, count)
            }
        }
        return output.toByteArray()
    }

    override fun writeFile(absolutePath: String, bytes: ByteArray): String {
        val allowedRoot = File("/storage/emulated/0/Android").canonicalFile
        val file = File(absolutePath).canonicalFile
        val dataRoot = File(allowedRoot, "data").path
        val obbRoot = File(allowedRoot, "obb").path
        val isAllowedAndroidFile = file.path.startsWith(dataRoot + File.separator) ||
            file.path.startsWith(obbRoot + File.separator)
        if (!file.path.startsWith(allowedRoot.path + File.separator) || !isAllowedAndroidFile) {
            throw SecurityException("Shizuku write path is outside Android/data or Android/obb.")
        }
        if (bytes.size > 10 * 1024 * 1024) {
            throw IllegalArgumentException("Save file exceeds 10 MB cloud sync limit.")
        }
        val parent = file.parentFile
            ?: throw IllegalArgumentException("Invalid save destination.")
        if (!parent.exists() && !parent.mkdirs()) {
            throw IllegalStateException("Unable to create the save destination folder.")
        }
        val canonicalParent = parent.canonicalFile
        if (!canonicalParent.path.startsWith(dataRoot + File.separator) &&
            !canonicalParent.path.startsWith(obbRoot + File.separator)
        ) {
            throw SecurityException("Shizuku write destination is outside Android/data or Android/obb.")
        }
        FileOutputStream(file).use { output ->
            output.write(bytes)
            output.flush()
        }
        return file.absolutePath
    }

    override fun destroy() {
        System.exit(0)
    }
}
