/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.fenix.ai

import android.app.Dialog
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.fragment.compose.content
import androidx.navigation.fragment.findNavController
import com.google.android.material.R as materialR
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import org.mozilla.fenix.theme.FirefoxTheme

/**
 * Bottom sheet fragment displaying the YX AI assistant chat.
 *
 * Follows the [org.mozilla.fenix.translations.TranslationsDialogFragment] pattern: a
 * [BottomSheetDialogFragment] that opens expanded to full height and hosts a Compose screen via
 * [content]. Nothing here runs at app startup — the fragment, its [AiApiKeys] and its
 * [AiChatClient] are only created when the user opens the panel from the browser menu.
 *
 * NOTE (central wiring): the settings button navigates with
 * `AiDialogFragmentDirections.actionAiDialogFragmentToAiSettingsFragment()`, which is generated
 * once nav_graph.xml gains the aiSettingsFragment destination and the action from this dialog.
 * Until that lands, that one call does not compile.
 */
class AiDialogFragment : BottomSheetDialogFragment() {

    private var behavior: BottomSheetBehavior<View>? = null

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog =
        super.onCreateDialog(savedInstanceState).apply {
            setOnShowListener {
                val bottomSheet = findViewById<View?>(materialR.id.design_bottom_sheet)
                bottomSheet?.let {
                    it.setBackgroundResource(android.R.color.transparent)
                    behavior = BottomSheetBehavior.from(it)
                    behavior?.peekHeight = resources.displayMetrics.heightPixels
                    behavior?.state = BottomSheetBehavior.STATE_EXPANDED
                    behavior?.skipCollapsed = true
                }
            }
        }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        // Created here — only when the panel is opened — never at app startup.
        val apiKeys = AiApiKeys(requireContext().applicationContext)
        val chatClient = AiChatClient(apiKeys)

        return content {
            FirefoxTheme {
                AiChatScreen(
                    apiKeys = apiKeys,
                    chatClient = chatClient,
                    onOpenSettings = {
                        findNavController().navigate(
                            AiDialogFragmentDirections.actionAiDialogFragmentToAiSettingsFragment(),
                        )
                    },
                )
            }
        }
    }
}
