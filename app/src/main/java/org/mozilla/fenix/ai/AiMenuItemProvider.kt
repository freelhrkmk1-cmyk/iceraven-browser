/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.fenix.ai

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import mozilla.components.compose.base.text.Text
import mozilla.components.compose.menu.data.MenuItem
import mozilla.components.compose.menu.data.MenuItemTitle
import mozilla.components.compose.menu.data.StandardMenuItem
import mozilla.components.compose.menu.store.MenuEvent
import mozilla.components.compose.menu.ui.MenuItemIconRes
import mozilla.components.ui.icons.R as iconsR
import org.mozilla.fenix.R
import org.mozilla.fenix.components.menu.MenuFragmentDirections
import org.mozilla.fenix.components.menu.MenuHost
import org.mozilla.fenix.components.menu.MenuItemProvider
import org.mozilla.fenix.components.menu.store.MenuAction

/**
 * [MenuItemProvider] for the menu item opening the YX AI assistant panel.
 *
 * The item is always shown: unlike Translate it does not depend on the current page, so there is
 * no per-tab state to observe.
 *
 * NOTE (central wiring): [onEvent] navigates with
 * `MenuFragmentDirections.actionMenuFragmentToAiDialogFragment()`, which is generated once
 * nav_graph.xml gains the aiDialogFragment destination and the action from menuFragment. Until
 * that lands, that one call does not compile. Registration (FenixMenuItem + factory branch +
 * menu configuration) is also central wiring — see the Batch A report for the exact snippets.
 */
class AiMenuItemProvider : MenuItemProvider {

    // Always visible, in the browser menu and in the customize-menu list alike.
    override val itemsFlow: StateFlow<List<MenuItem>> = MutableStateFlow(listOf(DEFAULT_MENU_ITEM))

    override fun handles(event: MenuEvent) = event == MenuAction.Navigate.AiAssistant

    override fun onEvent(event: MenuEvent, menu: MenuHost) {
        menu.navigate(MenuFragmentDirections.actionMenuFragmentToAiDialogFragment())
    }

    companion object {
        private val DEFAULT_MENU_ITEM =
            StandardMenuItem(
                title = MenuItemTitle(Text.Resource(R.string.ai_assistant_menu_item)),
                icon = MenuItemIconRes(iconsR.drawable.mozac_ic_sparkle_24),
                onClickEvent = MenuAction.Navigate.AiAssistant,
            )
    }
}
