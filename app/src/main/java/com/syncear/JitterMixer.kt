package com.syncear

import android.os.SystemClock
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Keeps a small adaptive jitter buffer per sender and mixes one 10 ms frame from
 * each sender at every playback tick.
 *
 * Each stream starts with a 20 ms buffer. If packets arrive late (a real network
 * hiccup, not just someone pausing), that stream's buffer grows by 10 ms, up to
 * [maxTarget]. After 5 s without problems it shrinks again, down to [minTarget].
 *
 * The local "hear my own voice" signal skips the jitter buffer entirely.
 */
class JitterMixer(
    private val minTarget: Int = 2,
    private val maxTarget: Int = 6,
    private val maxQueue: Int = 12,
) {
    private class Stream(now: Long, var target: Int) {
        val q = ArrayDeque<ShortArray>()
        var primed = false
        var lastSeq = Int.MIN_VALUE
        var lastPacket = 0L
        var level = 0f
        var underrunAt = 0L
        var stableSince = now
    }

    private val streams = HashMap<Int, Stream>()
    private val local = ArrayDeque<ShortArray>()
    private val pool = ArrayList<ShortArray>()
    private val acc = IntArray(Protocol.FRAME_SAMPLES)

    private fun obtain(): ShortArray =
        if (pool.isEmpty()) ShortArray(Protocol.FRAME_SAMPLES) else pool.removeAt(pool.size - 1)

    @Synchronized
    fun push(id: Int, seq: Int, src: ByteArray, off: Int, len: Int) {
        if (len != Protocol.FRAME_BYTES) return
        val now = SystemClock.elapsedRealtime()
        val s = streams.getOrPut(id) { Stream(now, minTarget) }
        if (s.lastSeq != Int.MIN_VALUE) {
            val d = seq - s.lastSeq
            if (d <= 0 && d > -500) return // duplicate / late packet
        }
        s.lastSeq = seq

        val f = obtain()
        var peak = 0
        var j = off
        for (i in 0 until Protocol.FRAME_SAMPLES) {
            val v = ((src[j].toInt() and 0xFF) or (src[j + 1].toInt() shl 8)).toShort()
            f[i] = v
            val a = abs(v.toInt())
            if (a > peak) peak = a
            j += 2
        }
        s.level = peak / 32768f
        s.lastPacket = now

        // A packet that shows up right after we ran dry means the network is jittery:
        // buffer a bit more for this sender. (A long gap is just someone pausing/muting.)
        if (!s.primed && s.underrunAt != 0L && now - s.underrunAt < 60) {
            s.target = min(maxTarget, s.target + 1)
            s.stableSince = now
        }
        s.underrunAt = 0L

        s.q.addLast(f)
        while (s.q.size > maxQueue) pool.add(s.q.removeFirst())
        if (!s.primed && s.q.size >= s.target) s.primed = true
    }

    /** Own mic for self-monitoring: played on the very next tick, no jitter buffer. */
    @Synchronized
    fun pushLocal(frame: ShortArray) {
        val f = obtain()
        System.arraycopy(frame, 0, f, 0, Protocol.FRAME_SAMPLES)
        local.addLast(f)
        while (local.size > 2) pool.add(local.removeFirst())
    }

    @Synchronized
    fun mix(out: ShortArray) {
        acc.fill(0)
        val now = SystemClock.elapsedRealtime()

        local.removeFirstOrNull()?.let { f ->
            for (i in acc.indices) acc[i] += f[i]
            pool.add(f)
        }

        val it = streams.values.iterator()
        while (it.hasNext()) {
            val s = it.next()
            if (now - s.lastPacket > 3000) {
                pool.addAll(s.q)
                it.remove()
                continue
            }
            if (!s.primed) continue
            val f = s.q.removeFirstOrNull()
            if (f == null) {
                s.primed = false // ran dry: rebuffer
                s.underrunAt = now
                continue
            }
            for (i in acc.indices) acc[i] += f[i]
            pool.add(f)

            // Latency crept up (burst / clock drift): skip a frame to catch up.
            if (s.q.size > s.target + 2) pool.add(s.q.removeFirst())

            // Stable for a while: try a smaller buffer.
            if (now - s.stableSince > 5000 && s.target > minTarget) {
                s.target = max(minTarget, s.target - 1)
                s.stableSince = now
            }
        }
        for (i in acc.indices) out[i] = acc[i].coerceIn(-32768, 32767).toShort()
    }

    /** Peak level of senders that sent audio in the last 300 ms. */
    @Synchronized
    fun activeLevels(now: Long): Map<Int, Float> =
        streams.filterValues { now - it.lastPacket < 300 }.mapValues { it.value.level }

    @Synchronized
    fun clear() {
        streams.clear()
        local.clear()
        pool.clear()
    }
}
