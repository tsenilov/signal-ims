package win.tshm.signalims.control

import java.io.*
import org.junit.Assert.*
import org.junit.Test

class ReadExitTest {
    @Test fun flushesTheWholeCombinedReport() {
        val bytes = ByteArrayOutputStream()
        val out = PrintStream(BufferedOutputStream(bytes))
        val profile = parallelForeground({ out.println("voice") }, { "profile" }, out::println)
        out.println(profile)
        assertEquals(0, bytes.size())
        assertEquals(0, readExitStatus(out))
        assertEquals(listOf("voice", "READ_MS", "profile"),
            bytes.toString().trim().lines().map { it.substringBefore(' ') })
    }

    @Test fun failedFlushIsNotASuccessfulCommand() {
        val pipe = object : OutputStream() {
            override fun write(b: Int) { throw IOException() }
        }
        val out = PrintStream(BufferedOutputStream(pipe))
        out.println("partial")
        assertEquals(1, readExitStatus(out))
    }
}
