package tv.own.owntv.player

/**
 * Sees a live picture that ExoPlayer is throwing away faster than it shows it.
 *
 * Fed the running totals of rendered and dropped frames once per health poll, it answers true when, over
 * the last [WINDOW_POLLS] polls, more than [MIN_DROPS] frames were dropped, more were dropped than shown,
 * *and* at least [MIN_BAD_POLLS] of those polls each dropped more than they showed. Measured on an Android 11
 * TCL whose `OMX.realtek.video.decoder` hands reordered 1080p59.94 pictures back in decode order: ExoPlayer
 * discards most of them as late, ~500 dropped against ~20 shown per 2.5 s poll — a 7.5 fps slideshow.
 * ExoPlayer cannot reorder a decoder's output, and mpv plays the same stream cleanly on the same TV, so the
 * answer is the other engine. A healthy 60 fps channel shows ~150 frames per poll and drops at most a few
 * dozen while it joins, so it never qualifies.
 *
 * The per-poll test keeps one burst from reading as a slideshow. When an IPTV proxy re-opens its upstream
 * mid-stream, the new session repeats ~10 s, so the TS timestamps jump back; ExoPlayer drops to the next
 * keyframe — ~240 frames at once at 30 fps — and the picture then waits for the clock. That burst lands in
 * one poll, or two when it straddles a poll; a slideshow drops more than it shows poll after poll. For a
 * steady rate the verdict is the same as without the per-poll test.
 */
internal class FrameDropWatch {
    private val frames = LongArray(WINDOW_POLLS + 1)
    private val drops = LongArray(WINDOW_POLLS + 1)
    private var count = 0

    fun reset() { count = 0 }

    fun poll(framesTotal: Long, droppedTotal: Long): Boolean {
        // A counter that went backwards belongs to a new decoder session: start the window over.
        if (count > 0 && (framesTotal < frames[(count - 1) % frames.size] || droppedTotal < drops[(count - 1) % drops.size])) count = 0
        frames[count % frames.size] = framesTotal
        drops[count % drops.size] = droppedTotal
        count++
        if (count <= WINDOW_POLLS) return false
        val oldest = count % frames.size
        val dropped = droppedTotal - drops[oldest]
        val shown = framesTotal - frames[oldest]
        if (dropped <= MIN_DROPS || dropped <= shown) return false
        var badPolls = 0
        for (i in 0 until WINDOW_POLLS) {
            val from = (oldest + i) % frames.size
            val to = (from + 1) % frames.size
            val pollDropped = drops[to] - drops[from]
            if (pollDropped >= MIN_DROPS / WINDOW_POLLS && pollDropped > frames[to] - frames[from]) badPolls++
        }
        return badPolls >= MIN_BAD_POLLS
    }

    companion object {
        const val WINDOW_POLLS = 4   // 4 × 2.5 s health polls
        const val MIN_DROPS = 100L
        /** A burst shorter than a poll touches at most two polls. */
        const val MIN_BAD_POLLS = 3
    }
}
