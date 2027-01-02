package io.github.himanshujain112.skytaps.control

import android.app.KeyguardManager
import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import io.github.himanshujain112.skytaps.chat.UserNotice

internal class LiveScreen(val view: Screen, val controls: List<AccessibilityNodeInfo>, val allowImage: Boolean)

private val restricted = setOf(
    // Keep overlays and billing surfaces protected, but allow reading Android Settings.
    // Settings screens are needed for guided setup, permissions, Wi-Fi, Bluetooth and device help.
    "com.android.systemui",
    "com.android.vending.billing", "com.android.systemui.accessibility"
)

internal fun PhoneService.readScreen(): LiveScreen {
    if (getSystemService(KeyguardManager::class.java).isKeyguardLocked)
        throw UserNotice("Unlock the phone first.")
    val root = rootInActiveWindow ?: throw UserNotice("No active app. Open an app and try again.")
    val app = root.packageName?.toString() ?: throw UserNotice("App unavailable.")
    if (app == packageName || app in restricted) throw UserNotice("Controls are paused on this protected screen.")
    val controls = mutableListOf<AccessibilityNodeInfo>()
    val items = mutableListOf<Item>()
    var count = 0
    var allowImage = true
    // Visit the complete exposed window before releasing any labels to the planner.
    // Fail closed on password fields, deep recursion or unusually large trees.
    fun visit(node: AccessibilityNodeInfo, depth: Int, inheritedRow: Int? = null): String {
        if (++count > 1200 || depth > 48) throw UserNotice("This screen is too complex. Try a simpler view.")
        if (node.isPassword) throw UserNotice("Private field detected. Continue by hand.")
        // Screen images stay on for ordinary text fields so Gemini consistently sees the screen.
        // Password fields stop reading entirely above.
        val row = node.collectionItemInfo?.rowIndex?.takeIf { it >= 0 } ?: inheritedRow
        val active = node.isVisibleToUser && node.isEnabled
        val tap = active && node.supportsClickAction()
        val edit = active && node.isEditable
        val scroll = active && node.isScrollable
        val hold = active && node.isLongClickable
        val custom = if (active) customActions(node) else emptyList()
        var label = if (node.isVisibleToUser) {
            listOf(node.contentDescription, node.hintText, if (!node.isEditable) node.text else null)
                .firstNotNullOfOrNull { value ->
                    value?.toString()?.trim()?.take(100)?.takeIf { it.isNotBlank() }
                }.orEmpty()
        } else ""
        if (node.isEditable && label.isBlank()) label = "Text field"
        val ownLabel = label.isNotBlank()
        val childLabels = mutableListOf<String>()
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val childLabel = visit(child, depth + 1, row)
            if (childLabel.isNotBlank() && childLabel !in childLabels) childLabels.add(childLabel)
        }
        if (label.isBlank() && !scroll) label = childLabels.take(3).joinToString(" ").take(100)
        val className = node.className?.toString().orEmpty()
        val roleDescription = node.extras.getCharSequence("AccessibilityNodeInfo.roleDescription")
            ?.toString()?.trim()?.take(40).orEmpty()
        val role = roleDescription.ifBlank {
            when {
                className.endsWith("CheckBox", true) -> "checkbox"
                className.endsWith("RadioButton", true) -> "radio button"
                className.endsWith("Switch", true) -> "switch"
                className.endsWith("Spinner", true) -> "dropdown"
                className.endsWith("ImageButton", true) || className.endsWith("Button", true) -> "button"
                node.isCheckable -> "checkable control"
                edit -> "text field"
                scroll -> "scroll region"
                tap -> "interactive control"
                else -> ""
            }
        }
        if (node.isVisibleToUser && (tap || edit || scroll || hold || ownLabel || role.isNotBlank() || custom.isNotEmpty())) {
            // Keep room for the parent scroll region and the app toolbar even on a long web page.
            if (items.size >= 120 || items.size >= 90 && !scroll && !edit && !tap && role.isBlank()) return label
            val rect = Rect().also(node::getBoundsInScreen)
            @Suppress("DEPRECATION") // isChecked works on every supported version.
            val state = when {
                node.isCheckable -> if (node.isChecked) "checked" else "unchecked"
                edit && node.isFocused -> "focused"
                node.isSelected -> "selected"
                node.isFocused -> "focused"
                else -> ""
            }
            val id = node.viewIdResourceName.orEmpty()
            val fieldValue = if (edit && !node.isShowingHintText) node.text?.toString() else null
            val link = tap && (node.extras.getCharSequence("AccessibilityNodeInfo.roleDescription")
                ?.toString()?.equals("link", ignoreCase = true) == true || node.className == "android.webkit.Link")
            val directions = if (scroll) node.actionList.mapNotNull {
                when (it) {
                    AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_UP -> "up"
                    AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN -> "down"
                    AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_LEFT -> "left"
                    AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_RIGHT -> "right"
                    else -> null
                }
            }.sorted().joinToString(" ") else ""
            items.add(Item(label, tap, edit, scroll, rect.flattenToString(), id, state, fieldValue, link, directions, hold, row, custom, role, node.isEnabled))
            controls.add(node)
        }
        return label
    }
    visit(root, 0)
    if (items.isEmpty()) throw UserNotice("No readable controls in this app.")
    return LiveScreen(Screen(app, root.windowId, items), controls, allowImage)
}

/** App-defined accessibility actions, such as a launcher's Remove, Uninstall or Move for a widget or icon. */
internal fun customActions(node: AccessibilityNodeInfo): List<String> = node.actionList.mapNotNull { action ->
    val id = action.id
    val framework = id in 0x01020000..0x0102FFFF || id in 1..0x200000 && id and (id - 1) == 0
    action.label?.toString()?.trim()?.take(40)?.takeIf { !framework && it.isNotBlank() && it.none(Char::isISOControl) }
}.distinct().take(8)

internal fun performCustomAction(node: AccessibilityNodeInfo, label: String): Boolean {
    val action = node.actionList.firstOrNull { it.label?.toString()?.trim()?.take(40) == label } ?: return false
    return node.performAction(action.id)
}


/** True only when Android exposes a separate on-screen input-method window. */
internal fun hasInputMethodWindow(windowTypes: Iterable<Int>): Boolean =
    windowTypes.any { it == AccessibilityWindowInfo.TYPE_INPUT_METHOD }

internal fun PhoneService.isInputMethodVisible(): Boolean =
    hasInputMethodWindow(windows.map { it.type })


/** Some Android views expose ACTION_CLICK even when isClickable is false. */
internal fun AccessibilityNodeInfo.supportsClickAction(): Boolean =
    isClickable || actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK }
