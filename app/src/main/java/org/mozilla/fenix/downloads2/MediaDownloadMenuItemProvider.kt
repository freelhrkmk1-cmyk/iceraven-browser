/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.fenix.downloads2

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import mozilla.components.browser.state.state.BrowserState
import mozilla.components.browser.state.store.BrowserStore
import mozilla.components.compose.base.text.Text
import mozilla.components.compose.menu.data.MenuItem
import mozilla.components.compose.menu.data.MenuItemTitle
import mozilla.components.compose.menu.data.StandardMenuItem
import mozilla.components.compose.menu.store.MenuEvent
import mozilla.components.compose.menu.ui.MenuItemIconRes
import mozilla.components.compose.menu.ui.MenuItemState
import mozilla.components.ui.icons.R as iconsR
import org.mozilla.fenix.R
import org.mozilla.fenix.components.menu.MenuHost
import org.mozilla.fenix.components.menu.MenuItemProvider
import org.mozilla.fenix.components.menu.MenuTarget
import org.mozilla.fenix.components.menu.store.MenuAction

/**
 * [MenuItemProvider] for the media download menu item ("Tải video").
 *
 * Shown in the browser menu's "More" submenu (see the wiring: `FenixMenuItem.DownloadVideo`
 * + `BrowserMenuConfiguration`). The item is enabled only for http(s) pages — there is
 * nothing to download on internal pages. Tapping it dismisses the menu and opens
 * [MediaDownloadDialogFragment] through [onDownloadVideoRequested]; the dialog owns
 * the whole download flow (scan → quality picker → download).
 *
 * @param browserStore [BrowserStore] used to read the current tab's URL.
 * @param target [MenuTarget] for which this menu item is shown.
 * @param onDownloadVideoRequested Callback invoked with the current tab id when the
 *   user taps the item. Wired centrally (MenuFragment) to show the download dialog.
 * @param scope [CoroutineScope] tied to the menu's lifetime, keeping the item up to date.
 */
class MediaDownloadMenuItemProvider(
    private val browserStore: BrowserStore,
    private val target: MenuTarget,
    private val onDownloadVideoRequested: (tabId: String) -> Unit,
    scope: CoroutineScope,
) : MenuItemProvider {

    override val itemsFlow: StateFlow<List<MenuItem>> =
        if (target == MenuTarget.CustomizeMenu) {
            MutableStateFlow(listOf(DEFAULT_MENU_ITEM)).asStateFlow()
        } else {
            browserStore.stateFlow
                .distinctUntilChangedBy { target.browserSessionFrom(it)?.content?.url }
                .map { listOfNotNull(it.downloadVideoItem()) }
                .stateIn(
                    scope = scope,
                    started = SharingStarted.Eagerly,
                    initialValue = listOfNotNull(browserStore.state.downloadVideoItem()),
                )
        }

    override fun handles(event: MenuEvent) = event == MenuAction.Navigate.DownloadVideo

    override fun onEvent(event: MenuEvent, menu: MenuHost) {
        if (event != MenuAction.Navigate.DownloadVideo) {
            return
        }
        val tabId = target.browserSessionFrom(browserStore.state)?.id ?: return
        menu.dismiss()
        onDownloadVideoRequested(tabId)
    }

    private fun BrowserState.downloadVideoItem(): MenuItem? {
        val tab = target.browserSessionFrom(this) ?: return null
        val isHttpPage = tab.content.url.startsWith("http")
        return DEFAULT_MENU_ITEM.copy(
            onClickEvent = MenuAction.Navigate.DownloadVideo,
            state = if (isHttpPage) MenuItemState.DEFAULT else MenuItemState.DISABLED,
        )
    }

    companion object {
        private val DEFAULT_MENU_ITEM =
            StandardMenuItem(
                title = MenuItemTitle(Text.Resource(R.string.media_download_menu_title)),
                icon = MenuItemIconRes(iconsR.drawable.mozac_ic_download_24),
            )
    }
}
