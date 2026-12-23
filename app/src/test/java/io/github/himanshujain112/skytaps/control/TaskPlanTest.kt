package io.github.himanshujain112.skytaps.control

import io.github.himanshujain112.skytaps.chat.UserNotice
import org.junit.Assert.*
import org.junit.Test

class TaskPlanTest {
    private fun kinds(plan: TaskPlan) = plan.parts.map { it.kind }

    @Test fun splitsALongCrossAppRequestIntoOrderedParts() {
        val plan = TaskPlan.parse("Open Instagram, find the photo of my pet I took today, post it as a story, " +
            "then open YouTube, the last video I was watching, pause at the scene where a man in sunglasses appears, then tell me.")
        assertEquals(listOf(TaskPlan.Kind.LAUNCH, TaskPlan.Kind.VISUAL, TaskPlan.Kind.LAUNCH, TaskPlan.Kind.VISUAL,
            TaskPlan.Kind.WATCH, TaskPlan.Kind.REPORT), kinds(plan))
        assertEquals("Instagram", plan.parts[0].target)
        assertEquals("find the photo of my pet I took today, post it as a story", plan.parts[1].text)
        assertEquals("YouTube", plan.parts[2].target)
        assertEquals("the last video I was watching", plan.parts[3].text)
        assertEquals("a man in sunglasses appears", plan.parts[4].target)
        assertEquals("pause", plan.parts[4].action)
    }

    @Test fun nothingIsAppSpecific() {
        val plan = TaskPlan.parse("Launch Spotify and then play my liked songs; then go to Settings, stop when the battery page shows 50%")
        assertEquals(listOf(TaskPlan.Kind.LAUNCH, TaskPlan.Kind.VISUAL, TaskPlan.Kind.LAUNCH, TaskPlan.Kind.WATCH), kinds(plan))
        assertEquals("Spotify", plan.parts[0].target)
        assertEquals("Settings", plan.parts[2].target)
        assertEquals("the battery page shows 50%", plan.parts[3].target)
        // Content after "open" is not mistaken for an app.
        assertEquals(TaskPlan.Kind.VISUAL, TaskPlan.parse("open the last video I watched").parts.single().kind)
        // A single plain request stays one part, commas included.
        assertEquals(1, TaskPlan.parse("find the red shoes, size 42, under 50 dollars").parts.size)
    }

    @Test fun persianRequestsAreSplitTheSameWay() {
        val plan = TaskPlan.parse("اینستاگرام رو باز کن، عکس امروز سگم رو استوری کن، بعد یوتیوب رو باز کن، آخرین ویدیو رو پخش کن، وقتی مردی با عینک آفتابی اومد نگهش دار")
        assertEquals(listOf(TaskPlan.Kind.LAUNCH, TaskPlan.Kind.VISUAL, TaskPlan.Kind.LAUNCH, TaskPlan.Kind.VISUAL,
            TaskPlan.Kind.WATCH), kinds(plan))
        assertEquals("اینستاگرام", plan.parts[0].target)
        assertEquals("یوتیوب", plan.parts[2].target)
        assertEquals("مردی با عینک آفتابی اومد", plan.parts[4].target)
        assertEquals("pause", plan.parts[4].action)
    }

    @Test fun keepsProgressAndBudgetAcrossPartsAndApps() {
        val plan = TaskPlan("a then b", listOf(TaskPlan.Part(TaskPlan.Kind.LAUNCH, "open a", "a"),
            TaskPlan.Part(TaskPlan.Kind.VISUAL, "do b")), maxSteps = 3)
        plan.spend("Opened A")
        plan.complete("opened A")
        assertEquals(TaskPlan.Kind.VISUAL, plan.current?.kind)
        assertTrue(plan.context().contains("Part 2 of 2"))
        assertTrue(plan.context().contains("opened A"))
        plan.spend("Tap “B”?")
        plan.spend("Tap “C”?")
        assertEquals(0, plan.remainingSteps)
        assertThrows(UserNotice::class.java) { plan.spend("one more") }
        assertEquals(listOf("Opened A", "Tap “B”?", "Tap “C”?"), plan.history)
        plan.complete("did b")
        assertTrue(plan.finished)
        assertEquals("Done: opened A; did b.", plan.summary())
    }

    @Test fun defaultBudgetFitsLongTasks() {
        assertEquals(40, PhoneService.STEP_BUDGET)
        assertEquals(600_000L, PhoneService.TASK_MILLIS)
        assertEquals(40, TaskPlan.parse("do something").remainingSteps)
    }
}
