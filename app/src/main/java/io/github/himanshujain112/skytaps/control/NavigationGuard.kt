package io.github.himanshujain112.skytaps.control

/**
 * A phone task may use only the controls needed for the spoken goal.
 * Navigation surfaces are never a safe default when the user asked for an in-app operation.
 */
internal object NavigationGuard {
    private val navigation = Regex(
        "(?iu)(?:\\bmenu\\b|\\bsettings?\\b|\\bdrawer\\b|\\bnavigation\\b|\\bmore options?\\b|" +
            "\\bside panel\\b|\\bpreferences\\b|\\btoolbar menu\\b|\\boverflow\\b|" +
            "меню|настройк\\p{L}*|боков\\p{L}* панел\\p{L}*|навигац\\p{L}*|дополнительн\\p{L}* параметр\\p{L}*)"
    )
    private val explicitNavigation = Regex(
        "(?iu)(?:\\b(?:open|show|go to|navigate to|enter|tap|click|press|close|dismiss|hide)\\b.{0,50}\\b(?:menu|settings?|drawer|navigation|preferences|side panel)\\b|" +
            "\\b(?:menu|settings?|drawer|navigation|preferences|side panel)\\b.{0,50}\\b(?:open|show|go to|navigate|enter|tap|click|press|close|dismiss|hide)\\b|" +
            "(?:откро\\p{L}*|нажм\\p{L}*|покаж\\p{L}*|перейд\\p{L}*|зайд\\p{L}*|закро\\p{L}*|скро\\p{L}*).{0,50}(?:меню|настройк\\p{L}*|панел\\p{L}*)|" +
            "(?:меню|настройк\\p{L}*|панел\\p{L}*).{0,50}(?:откро\\p{L}*|покаж\\p{L}*|перейд\\p{L}*|закро\\p{L}*|скро\\p{L}*)|" +
            "(?:назад|вернись|вернуться)|\\b(?:back|go back|back button)\\b)"
    )

    fun blocks(step: Step, screen: Screen, goal: String): Boolean {
        if (step.kind != Kind.TAP) return false
        val item = screen.items.getOrNull(step.target) ?: return true
        val id = item.viewId.substringAfterLast('/').replace(Regex("(?<=[a-z0-9])(?=[A-Z])"), " ").replace('_', ' ').replace('-', ' ')
        val semanticTarget = "${item.label} $id"
        val navTarget = navigation.containsMatchIn(semanticTarget)
        val bounds = item.box()
        // A blank control in the top-left app-bar corner is commonly a hamburger/drawer icon.
        // Do not guess its purpose during an unrelated task.
        val unlabeledTopLeft = item.label.isBlank() &&
            bounds != null && bounds.left <= 160 && bounds.top <= 180
        if (!navTarget && !unlabeledTopLeft) return false
        return !explicitNavigation.containsMatchIn(goal)
    }

    fun blocksSwipe(x1: Int, y1: Int, x2: Int, y2: Int, goal: String): Boolean =
        x1 <= 80 && x2 - x1 >= 80 && kotlin.math.abs(y2 - y1) <= 180 &&
            !explicitNavigation.containsMatchIn(goal)

    fun blocksPoint(x: Int, y: Int, goal: String): Boolean =
        x in 0..160 && y in 0..180 && !explicitNavigation.containsMatchIn(goal)

    fun openedUnexpectedNavigation(before: Screen, after: Screen, goal: String): Boolean {
        if (explicitNavigation.containsMatchIn(goal)) return false
        if (before.app != after.app || before.window != after.window) return false
        val beforeTargets = before.items.map { "${it.label} ${it.viewId.substringAfterLast('/').replace('_', ' ').replace('-', ' ')}" }.toSet()
        return after.items.any { item ->
            val target = "${item.label} ${item.viewId.substringAfterLast('/').replace('_', ' ').replace('-', ' ')}"
            target !in beforeTargets && navigation.containsMatchIn(target)
        }
    }
}
