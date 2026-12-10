package com.syncear

import android.os.SystemClock
import kotlin.math.abs

/**
 * Keeps a small jitter buffer per sender and mixes one 10 ms frame from each
 * sender at every playback tick.
 *
 * @param target frames to buffer before a stream starts playing (4 = 40 ms)
 * @param max    hard cap on buffered frames per stream; the oldest are dropped
 */
class JitterMixer(private val target: Int = 4, private val max: Int = 10) {

    private class Stream {
        val q = ArrayDeque<ShortArray>()
        var primed = false
        var lastSeq = Int.MIN_VALUE
        var lastPacket = 0L
        var level = 0f
    }

    private val streams = HashMap<Int, Stream>()
    private val pool = ArrayList<ShortArray>()
    private val acc = IntArray(Protocol.FRAME_SAMPLES)

    @Synchronized
    fun push(id: Int, seq: Int, src: ByteArray, off: Int, len: Int) {
        if (len != Protocol.FRAME_BYTES) return
        val s = streams.getOrPut(id) { Stream() }
        if (s.lastSeq != Int.MIN_VALUE) {
            val d = seq - s.lastSeq
            if (d <= 0 && d > -500) return // duplicate / late packet
        }
        s.lastSeq = seq

        val f = if (pool.isEmpty()) ShortArray(Protocol.FRAME_SAMPLES) else pool.removeAt(pool.size - 1)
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
        s.lastPacket = SystemClock.elapsedRealtime()
        s.q.addLast(f)
        while (s.q.size > max) pool.add(s.q.removeFirst())
        if (!s.primed && s.q.size >= target) s.primed = true
    }

    @Synchronized
    fun mix(out: ShortArray) {
        acc.fill(0)
        val now = SystemClock.elapsedRealtime()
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
                s.primed = false // underrun: rebuffer
                continue
            }
            for (i in acc.indices) acc[i] += f[i]
            pool.add(f)
            // If latency crept up (clock drift / burst), skip a frame to catch up.
            if (s.q.size > target + 2) pool.add(s.q.removeFirst())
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
        pool.clear()
    }
}
