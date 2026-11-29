package org.aevix.impl.utils

import android.net.Uri
import java.io.File
import java.io.FileNotFoundException
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.JarURLConnection
import java.net.MalformedURLException
import java.net.URL
import java.net.URLConnection
import java.util.jar.JarFile
import java.util.zip.ZipEntry
import sun.net.www.protocol.jar.Handler

/**
 * APK resource handler. The archive index is built once; each opened connection owns
 * its JarFile and closes it with the resource stream.
 */
internal class AevixURLStreamHandler(private val jarFileName: String) : Handler() {
    private data class EntryMetadata(val size: Long, val method: Int)

    private val fileUri: String = File(jarFileName).toURI().toString()
    private val entries: Map<String, EntryMetadata> =
        JarFile(jarFileName).use { jar ->
            buildMap {
                val enumeration = jar.entries()
                while (enumeration.hasMoreElements()) {
                    val entry = enumeration.nextElement()
                    put(entry.name, EntryMetadata(entry.size, entry.method))
                }
            }
        }

    fun getEntryUrlOrNull(entryName: String): URL? {
        if (entryName !in entries) return null
        return try {
            val encodedName = Uri.encode(entryName, "/")
            URL("jar", null, -1, "$fileUri!/$encodedName", this)
        } catch (e: MalformedURLException) {
            throw RuntimeException("Invalid entry name: $entryName", e)
        }
    }

    @Throws(IOException::class)
    override fun openConnection(url: URL): URLConnection = ClassPathURLConnection(url)

    private inner class ClassPathURLConnection(url: URL) : JarURLConnection(url) {
        private var connectionJarFile: JarFile? = null
        private var jarEntry: ZipEntry? = null
        private var jarInput: InputStream? = null
        private var closed = false

        init {
            useCaches = false
        }

        override fun setUseCaches(usecaches: Boolean) {
            super.setUseCaches(false)
        }

        @Throws(IOException::class)
        override fun connect() {
            if (closed) throw IOException("JarURLConnection has been closed")
            if (connected) return

            val opened = JarFile(jarFileName)
            try {
                jarEntry = opened.getEntry(entryName)
                    ?: throw FileNotFoundException("URL=$url, zipfile=$jarFileName")
                connectionJarFile = opened
                connected = true
            } catch (t: Throwable) {
                runCatching { opened.close() }
                throw t
            }
        }

        @Throws(IOException::class)
        override fun getJarFile(): JarFile {
            connect()
            return connectionJarFile ?: throw IOException("JarURLConnection is closed")
        }

        @Throws(IOException::class)
        override fun getInputStream(): InputStream {
            connect()
            if (jarInput == null) {
                val input =
                    try {
                        connectionJarFile!!.getInputStream(jarEntry)
                    } catch (t: Throwable) {
                        closeConnection()
                        throw t
                    }
                jarInput =
                    object : FilterInputStream(input) {
                        override fun close() {
                            try {
                                super.close()
                            } finally {
                                closeConnection()
                            }
                        }
                    }
            }
            return jarInput!!
        }

        private fun closeConnection() {
            if (closed) return
            closed = true
            runCatching { connectionJarFile?.close() }
            connectionJarFile = null
        }

        override fun getContentType(): String =
            guessContentTypeFromName(entryName) ?: "content/unknown"

        override fun getContentLength(): Int {
            val size = entries[entryName]?.size ?: return -1
            return if (size in 0..Int.MAX_VALUE.toLong()) size.toInt() else -1
        }
    }
}
