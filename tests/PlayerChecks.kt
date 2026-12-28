// JVM-only checks. Compile with ArtistCredits.kt, AiWindowPlan.kt, PlaybackQueue.kt and CollapseGesture.kt.
import com.overdose.player.audio.artistNames
import com.overdose.player.audio.creditedTo
import com.overdose.player.audio.matchesRelease
import com.overdose.player.audio.releaseSlug
import com.overdose.player.audio.PlaybackQueue
import com.overdose.player.audio.AiWindowPlan
import com.overdose.player.audio.N_SAMPLES
import com.overdose.player.ui.shouldCollapse

fun main() {
    check(matchesRelease("Midix","HYPERPOP ATTACK","Midix – HYPERPOP ATTACK | Риса за Творчество"))
    check(matchesRelease("MIDIX","Твои фото","Midix — Твои фото: рецензии и оценки | РЗТ"))
    check(matchesRelease("тёмный принц","MILITANTUM","темный принц – MILITANTUM | РЗТ"))
    check(!matchesRelease("Midix","Твои фото","Другой — Твои фото: рецензии и оценки | РЗТ"))
    check(!matchesRelease("Midix","Твои фото","Midix — Твои фото (Remix) | РЗТ"))
    check(!matchesRelease("Midix","Твои фото","Страница не найдена"))
    check(releaseSlug("Твои фото") == "tvoi-foto")
    check(artistNames("Fear, and Loathing in Las Vegas").size == 1)
    check(artistNames("Tyler, The Creator").size == 1)
    check(artistNames("AC/DC").size == 1)
    check(artistNames("А, Б feat. В; А") == listOf("А", "Б", "В"))
    check(creditedTo("Earth, Wind & Fire", "Earth, Wind & Fire"))
    check(creditedTo("One ft. Two", "TWO"))
    check(!creditedTo("One ft. Two", "Tw"))
    val queue = PlaybackQueue<Int>(kotlin.random.Random(42))
    check(queue.move(1) == null)
    repeat(100) {
        val list = (0..it).toList()
        val first = queue.start(list, null, true)
        val sequence = listOf(first) + List(it) { checkNotNull(queue.move(1, automatic = true)) }
        check(sequence.sorted() == list)
        check(queue.move(1, automatic = true) == null)
        for (i in sequence.lastIndex - 1 downTo 0) check(queue.move(-1) == sequence[i])
        queue.changeMode(false)
        check(queue.move(1) == (first + 1) % list.size)
        check(queue.move(-1) == first)
        queue.changeMode(true)
        check(queue.order.first() == first && queue.order.sorted() == list)
        check(queue.start(list, list.last(), false) == list.last())
        check(queue.move(1, automatic = true) == null)
    }
    println("Passed 100 queue sizes, shuffle, history, mode changes and automatic stop")
    check(!shouldCollapse(0f, 800f, 1200f))
    check(!shouldCollapse(0.02f, 800f, 1200f))
    check(!shouldCollapse(0.12f, 800f, 100f))
    check(shouldCollapse(0.05f, 800f, 1000f))
    check(shouldCollapse(0.2f, 800f, 0f))
    check(shouldCollapse(0.21f, 360f, 0f))
    check(!shouldCollapse(0.30f, 800f, -1000f))

    val n = N_SAMPLES.toLong()
    var checked = 0
    for (percent in 5..40 step 5) {
        val minOverlap = n * percent / 100
        val stride = n - minOverlap
        val lengths = listOf(1L, n - 1, n, n + 1, 3 * n / 2, 44100L * 180) +
            (1..100).flatMap { steps -> (-2..2).map { n + steps * stride + it } }
        for (frames in lengths) {
            val plan = AiWindowPlan(frames, percent)
            var covered = 0L
            for (i in 0 until plan.count) {
                val start = plan.start(i)
                check(start in 0 until frames)
                check(plan.overlap(i).toLong() == covered - start)
                if (i > 0) check(covered - start in minOverlap..n / 2)
                check(covered < frames)
                covered = start + n
            }
            check(covered >= frames)
            if (frames >= 3 * n / 2 && (frames - n) >= (plan.count - 1) * (n / 2)) {
                check(covered == frames)
            }
            if (plan.count > 1) check(n + (plan.count - 2) * stride < frames)
            checked++
        }
    }
    check(AiWindowPlan(44100L * 180, 5).count == 25)
    check(AiWindowPlan(44100L * 180, 25).count == 31)
    println("Passed 7 gesture decisions and $checked HTDemucs window plans")
}
