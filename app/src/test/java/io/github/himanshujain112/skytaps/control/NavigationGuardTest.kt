package io.github.himanshujain112.skytaps.control

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NavigationGuardTest {
    private fun item(label: String, id: String = "", bounds: String = "0,0,120,120") =
        Item(label, clickable = true, editable = false, scrollable = false, bounds = bounds, viewId = id)

    private fun screen(vararg items: Item) = Screen("com.example.traty", 1, items.toList())

    @Test fun blocksUnrequestedMenuAndSettingsControls() {
        val page = screen(item("Добавить"), item("Настройки", "com.example:id/settings"),
            item("", "com.example:id/navigation_drawer"))
        assertTrue(NavigationGuard.blocks(Step(Kind.TAP, 1), page, "Добавь трату конфеты 25"))
        assertTrue(NavigationGuard.blocks(Step(Kind.TAP, 2), page, "Добавь трату конфеты 25"))
    }

    @Test fun allowsNavigationOnlyWhenTheSpokenGoalRequestsIt() {
        val page = screen(item("Настройки", "com.example:id/settings"))
        assertFalse(NavigationGuard.blocks(Step(Kind.TAP, 0), page, "Открой настройки"))
        assertFalse(NavigationGuard.blocks(Step(Kind.TAP, 0), page, "Open settings"))
    }

    @Test fun doesNotBlockOrdinaryExpenseControls() {
        val page = screen(item("Описание"), item("Сумма"), item("Добавить"))
        for (index in page.items.indices) {
            assertFalse(NavigationGuard.blocks(Step(Kind.TAP, index), page, "Добавь трату конфеты 25"))
        }
    }

    @Test fun blocksCamelCaseSettingsIdsAndLeftEdgeDrawerSwipes() {
        val page = screen(item("", "com.example:id:openSettingsButton"))
        assertTrue(NavigationGuard.blocks(Step(Kind.TAP, 0), page, "Добавь трату конфеты 25"))
        assertTrue(NavigationGuard.blocksSwipe(0, 500, 260, 510, "Добавь трату конфеты 25"))
        assertFalse(NavigationGuard.blocksSwipe(0, 500, 260, 510, "Открой меню"))
    }

    @Test fun blocksUnlabelledTopLeftControlDuringUnrelatedTask() {
        val page = screen(item("", "", "12,24,88,96"), item("Добавить", bounds = "300,400,500,480"))
        assertTrue(NavigationGuard.blocks(Step(Kind.TAP, 0), page, "Добавь трату конфеты 25"))
        assertFalse(NavigationGuard.blocks(Step(Kind.TAP, 1), page, "Добавь трату конфеты 25"))
    }

    @Test fun detectsUnexpectedlyAppearingNavigationSurface() {
        val before = screen(item("Добавить"))
        val after = screen(item("Добавить"), item("Настройки", "com.example:id/settings"))
        assertTrue(NavigationGuard.openedUnexpectedNavigation(before, after, "Добавь трату конфеты 25"))
        assertFalse(NavigationGuard.openedUnexpectedNavigation(before, after, "Открой настройки"))
    }
}
