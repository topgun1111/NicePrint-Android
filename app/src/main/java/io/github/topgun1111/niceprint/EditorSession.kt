package io.github.topgun1111.niceprint

import android.content.Context
import java.io.File
import java.util.UUID

/** Imported copies belong to an open editor. Print snapshots and pending intake have their own storage. */
internal class EditorSession(context: Context) {
    private val directory = File(context.cacheDir, "editors")
    val files: File = synchronized(active) {
        directory.mkdirs()
        directory.listFiles().orEmpty().filterNot { it in active }.forEach(File::deleteRecursively)
        File(directory, UUID.randomUUID().toString()).also {
            check(it.mkdir()) { "Could not create a temporary editor." }
            active.add(it)
        }
    }

    fun clear(): Boolean = synchronized(active) {
        files.listFiles().orEmpty().map { it.deleteRecursively() }.all { it }
    }

    fun close() = synchronized(active) {
        files.deleteRecursively()
        active.remove(files)
        Unit
    }

    companion object {
        private val active = mutableSetOf<File>()

        fun cleanPreviousWorkspace(context: Context) {
            val previous = File(context.filesDir, "workspace")
            context.cacheDir.listFiles { file -> file.isFile &&
                file.name.matches(Regex("(ipp-.*\\.(pdf|pwg)|export-.*\\.tmp)")) }
                .orEmpty().forEach(File::delete)
            previous.listFiles().orEmpty().filterNot { it.name == "capture" }.forEach(File::deleteRecursively)
            // Prior versions kept a duplicate PDF for every acknowledged capture.
            File(previous, "capture").listFiles { file -> file.extension == "done" }.orEmpty().forEach {
                File(it.parentFile, it.nameWithoutExtension + ".pdf").delete()
            }
        }
    }
}
