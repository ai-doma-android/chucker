package com.chuckerteam.chucker.internal.support

import okio.Buffer
import okio.ForwardingSource
import okio.Source

internal class LimitingSource(
    delegate: Source,
    private val bytesCountThreshold: Long,
) : ForwardingSource(delegate) {
    private var bytesRead = 0L
    val isThresholdReached get() = bytesRead >= bytesCountThreshold

    override fun read(sink: Buffer, byteCount: Long): Long {
        if (byteCount == 0L) return 0L
        if (isThresholdReached) return -1L
        return super.read(sink, minOf(byteCount, bytesCountThreshold - bytesRead)).also {
            if (it > 0) bytesRead += it
        }
    }
}
