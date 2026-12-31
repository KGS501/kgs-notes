package com.kgs.notes.engine

import java.io.InputStream
import java.io.Writer
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.Properties
import java.util.concurrent.ConcurrentHashMap
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteIfExists
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private const val TEMP_FILE_PREFIX = ".kgs-tmp-"
private const val TEMP_FILE_SUFFIX = ".tmp"

/**
 * Per-key coroutine mutex with atomic reference-counted eviction so unused keys never accumulate.
 */
internal class KeyedMutex<K : Any> {
    private class Entry {
        val mutex = Mutex()
        var waiters = 0
    }

    private val entries = ConcurrentHashMap<K, Entry>()

    internal val activeKeyCount: Int get() = entries.size

    suspend fun <T> withLock(key: K, action: suspend () -> T): T {
        val entry = acquire(key)
        return try {
            entry.mutex.withLock { action() }
        } finally {
            release(key, entry)
        }
    }

    private fun acquire(key: K): Entry = checkNotNull(
        entries.compute(key) { _, existing ->
            val entry = existing ?: Entry()
            entry.waiters += 1
            entry
        },
    )

    private fun release(key: K, entry: Entry) {
        entries.compute(key) { _, existing ->
            if (existing !== entry) {
                existing
            } else {
                existing.waiters -= 1
                if (existing.waiters <= 0) null else existing
            }
        }
    }
}

internal fun listPropertyRecords(directory: Path): List<Path> {
    val result = mutableListOf<Path>()
    Files.newDirectoryStream(directory, "*.properties").use { stream ->
        for (entry in stream) {
            if (Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS)) {
                result.add(entry)
            }
        }
    }
    result.sort()
    return result
}

internal fun syncFile(path: Path) {
    try {
        FileChannel.open(path, StandardOpenOption.WRITE).use { channel ->
            channel.force(true)
        }
    } catch (_: UnsupportedOperationException) {
        // Non-native filesystems may not support FileChannel.force.
    }
}

internal fun moveAtomically(from: Path, to: Path) {
    try {
        Files.move(from, to, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    } catch (_: AtomicMoveNotSupportedException) {
        Files.move(from, to, StandardCopyOption.REPLACE_EXISTING)
    }
}

internal fun writeTempAndMoveAtomically(path: Path, write: (Path) -> Unit) {
    val parent = requireNotNull(path.parent) { "Target path must have a parent directory" }
    parent.createDirectories()
    val temporary = Files.createTempFile(parent, TEMP_FILE_PREFIX, TEMP_FILE_SUFFIX)
    try {
        write(temporary)
        syncFile(temporary)
        moveAtomically(temporary, path)
    } finally {
        temporary.deleteIfExists()
    }
}

internal fun writeTextAtomically(path: Path, content: String) {
    writeTempAndMoveAtomically(path) { temporary ->
        Files.newBufferedWriter(
            temporary,
            StandardCharsets.UTF_8,
            StandardOpenOption.TRUNCATE_EXISTING,
            StandardOpenOption.WRITE,
        ).use { writer ->
            writer.write(content)
        }
    }
}

internal fun writeStreamAtomically(path: Path, content: InputStream) {
    writeTempAndMoveAtomically(path) { temporary ->
        Files.newOutputStream(
            temporary,
            StandardOpenOption.TRUNCATE_EXISTING,
            StandardOpenOption.WRITE,
        ).use { output ->
            content.copyTo(output)
        }
    }
}

internal fun writePropertiesAtomically(path: Path, properties: Properties) {
    writeTempAndMoveAtomically(path) { temporary ->
        Files.newBufferedWriter(
            temporary,
            StandardCharsets.UTF_8,
            StandardOpenOption.TRUNCATE_EXISTING,
            StandardOpenOption.WRITE,
        ).use { writer: Writer ->
            properties.store(writer, null)
        }
    }
}
