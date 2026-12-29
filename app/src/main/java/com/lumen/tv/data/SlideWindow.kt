package com.lumen.tv.data

/**
 * Local slide window: the visited/peeked slides around the current one,
 * position-keyed and tagged with the bucket/total they were fetched at.
 *
 * Mutable state lives on the main dispatcher only (see SlideshowViewModel):
 * window fills switch to IO solely for the peek call and apply results back
 * on main, so this class needs no synchronization.
 */
class SlideWindow(private val maxSize: Int) {
    private val slides = LinkedHashMap<Long, Slide>()

    var total: Long? = null
        private set

    var bucket: SizeBucket? = null
        private set

    fun keys(): Set<Long> = slides.keys.toSet()

    /** The slide at [position], or null when the window is tagged differently or holds no entry there. */
    fun lookup(position: Long, bucket: SizeBucket, total: Long): Slide? =
        if (this.bucket != bucket) null else slides[position]?.takeIf { it.total == total }

    /** Store the current slide, trimming around it. */
    fun remember(slide: Slide, bucket: SizeBucket) {
        ensureTagged(slide.total, bucket)
        slides[slide.position] = slide
        trim(slide.position)
    }

    /** Add peeked slides, trimming around [center] when given. */
    fun add(entries: List<PeekEntry>, total: Long, bucket: SizeBucket, center: Long?) {
        ensureTagged(total, bucket)
        entries.forEach { slides[it.position] = Slide(it.position, total, it.item) }
        if (center != null) trim(center)
    }

    fun clear() {
        slides.clear()
        total = null
        bucket = null
    }

    /** True when the window has no usable entries or misses a neighbour of [position] in direction [dir]. */
    fun missing(position: Long, total: Long, bucket: SizeBucket, dir: Long, count: Long): Boolean =
        bucket != this.bucket || (1..count).any { (position + dir * it).mod(total) !in slides }

    private fun ensureTagged(total: Long, bucket: SizeBucket) {
        if (this.bucket != bucket || this.total != total) {
            slides.clear()
            this.bucket = bucket
            this.total = total
        }
    }

    /** Keep the [maxSize] slides closest (circularly) to [center]. */
    private fun trim(center: Long) {
        val total = this.total ?: return
        if (total <= 0L || slides.size <= maxSize) return
        val keep = slides.keys
            .sortedBy { pos -> minOf((pos - center).mod(total), (center - pos).mod(total)) }
            .take(maxSize)
            .toSet()
        slides.keys.retainAll(keep)
    }
}
