package org.lineageos.pcdisks

import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.SystemProperties
import java.io.Closeable
import java.io.FileDescriptor
import java.io.IOException
import org.lineageos.pcdisks.core.DisksClient
import org.lineageos.pcdisks.core.Transport

/** One connection to /dev/socket/pc_disksd. */
class LocalSocketTransport(private val socket: LocalSocket) : Transport, Closeable {
    private val reader = socket.inputStream.bufferedReader(Charsets.UTF_8)

    override fun send(line: String) {
        socket.outputStream.write(line.toByteArray(Charsets.UTF_8))
        socket.outputStream.flush()
    }

    /**
     * LocalSocket attaches the pending descriptors to every write until they are cleared, so they go with this
     * line's single write and are dropped right after (as PcInstaller does).
     */
    override fun sendWithFile(line: String, file: FileDescriptor) {
        socket.setFileDescriptorsForSend(arrayOf(file))
        try {
            send(line)
        } finally {
            socket.setFileDescriptorsForSend(null)
        }
    }

    override fun readLine(): String? = reader.readLine()

    override fun close() = socket.close()
}

/** Opens a connection per task, starting pc-disksd first when it is not running yet. */
object DaemonConnection {
    private const val SERVICE = "pc_disksd"
    private const val TRIES = 25
    private const val WAIT_MS = 200L

    /**
     * Runs block with a connected client; null when the service cannot be reached. onOpen gets the connection,
     * which a long job closes to stop pc-disksd (it stops when the app hangs up).
     */
    fun <T> withClient(onOpen: (Closeable) -> Unit = {}, block: (DisksClient) -> T): T? {
        val transport = connect() ?: return null
        onOpen(transport)
        return transport.use { block(DisksClient(it)) }
    }

    private fun connect(): LocalSocketTransport? {
        tryConnect()?.let { return it }
        SystemProperties.set("ctl.start", SERVICE)
        repeat(TRIES) {
            Thread.sleep(WAIT_MS)
            tryConnect()?.let { return it }
        }
        return null
    }

    private fun tryConnect(): LocalSocketTransport? {
        val socket = LocalSocket()
        return try {
            socket.connect(LocalSocketAddress(SERVICE, LocalSocketAddress.Namespace.RESERVED))
            LocalSocketTransport(socket)
        } catch (e: IOException) {
            socket.close()
            null
        }
    }
}
