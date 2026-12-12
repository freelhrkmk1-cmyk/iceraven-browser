/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.fenix.novel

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
 * [MenuItemProvider] for the novel TXT download menu item ("Tải truyện TXT").
 *
 * Shown in the browser menu's "More" submenu (see the wiring snippet in the feature
 * report: `FenixMenuItem.DownloadNovel` + `BrowserMenuConfiguration`). The item is
 * enabled only for http(s) pages — there is nothing to download on internal pages.
 * Tapping it dismisses the menu and opens [NovelDownloadDialogFragment] through
 * [onDownloadNovelRequested]; the dialog owns the whole download flow.
 *
 * @param browserStore [BrowserStore] used to read the current tab's URL.
 * @param target [MenuTarget] for which this menu item is shown.
 * @param onDownloadNovelRequested Callback invoked with the current tab id when the
 *   user taps the item. Wired centrally (MenuFragment) to show the download dialog.
 * @param scope [CoroutineScope] tied to the menu's lifetime, keeping the item up to date.
 */
class NovelDownloadMenuItemProvider(
    private val browserStore: BrowserStore,
    private val target: MenuTarget,
    private val onDownloadNovelRequested: (tabId: String) -> Unit,
    private val onConvertTxtToEpubRequested: () -> Unit = {},
    scope: CoroutineScope,
) : MenuItemProvider {

    override val itemsFlow: StateFlow<List<MenuItem>> =
        if (target == MenuTarget.CustomizeMenu) {
            MutableStateFlow(listOf(DEFAULT_MENU_ITEM, EPUB_MENU_ITEM)).asStateFlow()
        } else {
            browserStore.stateFlow
                .distinctUntilChangedBy { target.browserSessionFrom(it)?.content?.url }
                .map { listOfNotNull(it.downloadNovelItem(), it.convertTxtToEpubItem()) }
                .stateIn(
                    scope = scope,
                    started = SharingStarted.Eagerly,
                    initialValue = listOfNotNull(
                        browserStore.state.downloadNovelItem(),
                        browserStore.state.convertTxtToEpubItem(),
                    ),
                )
        }

    override fun handles(event: MenuEvent) =
        event == MenuAction.Navigate.DownloadNovel || event == MenuAction.Navigate.ConvertTxtToEpub

    override fun onEvent(event: MenuEvent, menu: MenuHost) {
        if (event == MenuAction.Navigate.ConvertTxtToEpub) {
            menu.dismiss()
            onConvertTxtToEpubRequested()
            return
        }
        if (event != MenuAction.Navigate.DownloadNovel) {
            return
        }
        val tabId = target.browserSessionFrom(browserStore.state)?.id ?: return
        menu.dismiss()
        onDownloadNovelRequested(tabId)
    }

    private fun BrowserState.downloadNovelItem(): MenuItem? {
        val tab = target.browserSessionFrom(this) ?: return null
        val isHttpPage = tab.content.url.startsWith("http")
        return DEFAULT_MENU_ITEM.copy(
            onClickEvent = MenuAction.Navigate.DownloadNovel,
            state = if (isHttpPage) MenuItemState.DEFAULT else MenuItemState.DISABLED,
        )
    }

    private fun BrowserState.convertTxtToEpubItem(): MenuItem? {
        target.browserSessionFrom(this) ?: return null
        return EPUB_MENU_ITEM.copy(onClickEvent = MenuAction.Navigate.ConvertTxtToEpub)
    }

    companion object {
        private val DEFAULT_MENU_ITEM =
            StandardMenuItem(
                title = MenuItemTitle(Text.Resource(R.string.novel_download_menu_title)),
                icon = MenuItemIconRes(iconsR.drawable.mozac_ic_download_24),
            )
        private val EPUB_MENU_ITEM =
            StandardMenuItem(
                title = MenuItemTitle(Text.Resource(R.string.txt_epub_menu_title)),
                icon = MenuItemIconRes(iconsR.drawable.mozac_ic_download_24),
            )
    }
}
