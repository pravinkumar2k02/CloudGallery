package app.ptgallery.common.gallery

/** What the user did to an item in a backup browser. */
enum class ItemGesture { TAP, LONG_PRESS, CHECKBOX }

enum class ItemAction {
    /** Open it in the viewer. */
    OPEN,

    /** Select it or deselect it. */
    TOGGLE,
}

/**
 * One rule for every browser of backed-up items: a tap opens; a long press starts selecting;
 * while selecting, taps and the checkbox toggle.
 */
object BrowserSelection {
    fun resolve(gesture: ItemGesture, selectionActive: Boolean): ItemAction = when (gesture) {
        ItemGesture.TAP -> if (selectionActive) ItemAction.TOGGLE else ItemAction.OPEN
        ItemGesture.LONG_PRESS, ItemGesture.CHECKBOX -> ItemAction.TOGGLE
    }

    fun toggle(selection: Set<String>, id: String): Set<String> = if (id in selection) selection - id else selection + id
}
