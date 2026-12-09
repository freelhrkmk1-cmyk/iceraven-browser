/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.fenix.chinese

import mozilla.components.concept.engine.selection.SelectionActionDelegate

/**
 * Adds a "Tra cứu" (look up) action to the text-selection menu that appears
 * on a long press.
 *
 * How a long press reaches here: a long press on page text makes GeckoView
 * select the word and show the selection action menu. [HomeActivity] installs
 * a [DefaultSelectionActionDelegate] on every [EngineView]; this wrapper
 * delegates everything to it and adds one custom action on top. GeckoView's
 * [GeckoSelectionActionDelegate] merges the two action sets, asks this
 * wrapper whether the action is available for the current selection, and
 * routes the tap back through [performAction].
 *
 * The action is only offered when the selection contains a CJK character, so
 * it never appears on English/Vietnamese text. The dictionary itself is
 * loaded lazily inside the lookup sheet, not here.
 *
 * Note: `OnLongPressedListener` in this tree is the system back/forward
 * button long press — it has nothing to do with long-pressing page text, so
 * it is not used here.
 */
class ChineseLookupSelectionActionDelegate(
    private val wrapped: SelectionActionDelegate,
    private val lookupTitle: String,
    private val onLookupRequested: (String) -> Unit,
) : SelectionActionDelegate {

    override fun getAllActions(): Array<String> = wrapped.getAllActions() + ACTION_LOOKUP

    override fun isActionAvailable(id: String, selectedText: String): Boolean =
        when (id) {
            ACTION_LOOKUP -> containsChinese(selectedText)
            else -> wrapped.isActionAvailable(id, selectedText)
        }

    override fun getActionTitle(id: String): CharSequence? =
        when (id) {
            ACTION_LOOKUP -> lookupTitle
            else -> wrapped.getActionTitle(id)
        }

    override fun performAction(id: String, selectedText: String): Boolean =
        when (id) {
            ACTION_LOOKUP -> {
                onLookupRequested(selectedText)
                true
            }
            else -> wrapped.performAction(id, selectedText)
        }

    override fun sortedActions(actions: Array<String>): Array<String> =
        wrapped.sortedActions(actions)

    private fun containsChinese(text: String): Boolean =
        text.any { it.isCjk() }

    private fun Char.isCjk(): Boolean =
        this in '\u4E00'..'\u9FFF' || // CJK Unified Ideographs
            this in '\u3400'..'\u4DBF' || // CJK Extension A
            this in '\uF900'..'\uFAFF' // CJK Compatibility Ideographs

    companion object {
        /** Action id for the selection menu; also used by `HomeActivity.actionSorter`. */
        const val ACTION_LOOKUP = "YX_CHINESE_LOOKUP"
    }
}
