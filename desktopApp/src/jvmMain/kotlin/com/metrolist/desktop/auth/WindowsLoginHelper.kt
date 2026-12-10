package com.metrolist.desktop.auth

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

private object WindowsLoginHelperAnchor

internal fun resolveWindowsLoginHelper(): File {
    val helperName = "metro-wv2-helper.exe"
    val candidates =
        buildList {
            System.getProperty("compose.application.resources.dir")?.let(::File)?.let { dir ->
                add(File(dir, "windows/$helperName"))
                add(File(dir, helperName))
            }
            val appDir =
                runCatching {
                    File(
                        WindowsLoginHelperAnchor::class.java.protectionDomain.codeSource.location
                            .toURI(),
                    ).parentFile
                }.getOrNull()
            if (appDir != null) {
                add(File(appDir, "resources/windows/$helperName"))
                add(File(appDir, "resources/$helperName"))
                appDir.parentFile?.let { parent ->
                    add(File(parent, "resources/windows/$helperName"))
                    add(File(parent, "resources/$helperName"))
                }
            }
            add(File("desktopApp/src/desktopMain/resources/windows/$helperName"))
            add(File("src/desktopMain/resources/windows/$helperName"))
        }
    return candidates.firstOrNull { it.isFile } ?: candidates.first()
}

internal suspend fun readWindowsLoginHelperOutput(builder: ProcessBuilder): String =
    withContext(Dispatchers.IO) {
        val process = builder.redirectErrorStream(false).redirectError(ProcessBuilder.Redirect.DISCARD).start()
        try {
            suspendCancellableCoroutine { continuation ->
                continuation.invokeOnCancellation { process.destroyForcibly() }
                try {
                    val bytes = process.inputStream.use { it.readNBytes(MAX_HELPER_OUTPUT_BYTES + 1) }
                    check(bytes.size <= MAX_HELPER_OUTPUT_BYTES) { "Login helper output exceeded the size limit" }
                    val content = if (process.waitFor() == 0) bytes.decodeToString() else ""
                    continuation.resume(content)
                } catch (error: Exception) {
                    continuation.resumeWithException(error)
                }
            }
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
    }

private const val MAX_HELPER_OUTPUT_BYTES = 1024 * 1024
