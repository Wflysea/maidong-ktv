package com.local.ktv

import java.util.ArrayDeque

/** 仅统计最近三秒的实际读取量，合并相邻读取以限制采样开销。由调用方的任务锁保护。 */
internal class TransferRate {
    private class Sample(val time: Long, var bytes: Long)
    private val samples = ArrayDeque<Sample>()
    private var first: Long? = null
    private val window = 3_000_000_000L

    private fun expire(now: Long) {
        while (samples.isNotEmpty() && now - samples.first.time >= window) samples.removeFirst()
    }

    fun record(bytes: Int, now: Long = System.nanoTime()) {
        if (bytes <= 0) return
        if (first == null) first = now
        expire(now)
        val last = samples.peekLast()
        if (last != null && now - last.time < 50_000_000L) last.bytes += bytes.toLong()
        else samples.addLast(Sample(now, bytes.toLong()))
    }

    fun bytesPerSecond(now: Long = System.nanoTime()): Long {
        val start = first ?: return 0L
        expire(now)
        val elapsed = (now - start).coerceIn(250_000_000L, window)
        return (samples.sumOf { it.bytes } * 1_000_000_000.0 / elapsed).toLong()
    }
}
