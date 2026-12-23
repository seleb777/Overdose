// JVM-only checks. Compile together with AiWindowPlan.kt and CollapseGesture.kt.
import com.overdose.player.audio.AiWindowPlan
import com.overdose.player.audio.N_SAMPLES
import com.overdose.player.ui.shouldCollapse

fun main() {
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
