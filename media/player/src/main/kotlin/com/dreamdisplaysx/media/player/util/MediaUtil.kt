package com.dreamdisplaysx.media.player.util

import kotlinx.io.IOException
import java.io.InputStream

/** Stateless helpers used by the media pipeline. */
object MediaUtil {
    private val BORING_STDERR = arrayOf(
        "Broken pipe",
        "Error muxing a packet",
        "Error submitting a packet to the muxer",
        "Error writing trailer",
        "Error closing file",
        "Terminating thread with return code",
        "Task finished with error code",
        // FFmpeg reports EINVAL ("Invalid argument") when the JVM side closes the output pipe (e.g. on
        // video stop / switch / warm park) while it is still trying to write a frame. That is a benign
        // teardown marker, not a decode failure, so it must not spam the WARN log as a real error.
        "Task finished with error: Invalid argument",
        "Terminating thread with error: Invalid argument",
        "Last message repeated",
    )

    private val TRANSIENT_MARKERS = arrayOf(
        "403", "Forbidden",
        "404", "Not Found",
        "429", "Too Many Requests",
        "503", "Service Unavailable",
        "502", "Bad Gateway",
        "Connection reset",
        "Connection refused",
        "Connection timed out",
        "Network is unreachable",
        "Operation timed out",
        "Server returned",
        "Not all references are available",
    )

    private const val STDERR_CAP_CHARS = 64 * 1024

    /** Returns true if [line] is not a known benign `FFmpeg` error that can be safely ignored. */
    fun isInterestingStderr(line: String): Boolean = BORING_STDERR.none { it in line }

    /** Appends [line] to [sb], dropping the oldest text once it exceeds [STDERR_CAP_CHARS] so long sessions don't leak. */
    fun appendCapped(sb: StringBuilder, line: String) {
        sb.append(line).append('\n')
        if (sb.length > STDERR_CAP_CHARS) sb.delete(0, sb.length - STDERR_CAP_CHARS / 2)
    }

    /** Truncates [s] to 120 chars for logging, appending the original length if it was truncated. */
    fun truncate(s: String?): String = truncate(s, 120)

    /** Truncates [s] to [maxChars] chars for logging, appending the original length if truncated. */
    fun truncate(s: String?, maxChars: Int): String = when {
        s == null -> "null"
        s.length <= maxChars -> s
        else -> s.substring(0, maxChars) + "...(${s.length})"
    }

    /**
     * Reads exactly [len] bytes from [input] into [buf], blocking until all bytes are read or the end of the stream is reached.
     * @throws IOException if an I/O error occurs. Returns the total number of bytes read, which may be less than [len] if
     * the end of the stream is reached.
     */
    @Throws(IOException::class)
    fun readFull(input: InputStream, buf: ByteArray, len: Int): Int {
        var total = 0
        while (total < len) {
            val n = input.read(buf, total, len - total)
            if (n < 0) return total
            total += n
        }
        return total
    }

    /**
     * Returns true if [stderr] contains any known markers of a transient error that may succeed on retry, such as network
     * errors or HTTP 5xx / 429 responses.
     */
    fun isTransientError(stderr: String): Boolean = TRANSIENT_MARKERS.any { it in stderr }
}
