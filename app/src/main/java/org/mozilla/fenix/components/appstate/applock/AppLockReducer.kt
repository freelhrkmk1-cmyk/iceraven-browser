/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.fenix.components.appstate.applock

import org.mozilla.fenix.components.AppStore
import org.mozilla.fenix.components.appstate.AppAction.AppLockAction
import org.mozilla.fenix.components.appstate.AppState

/** [AppStore] reducer of [AppLockAction]s. Mirrors PrivateBrowsingLockReducer. */
internal object AppLockReducer {
    fun reduce(state: AppState, action: AppLockAction): AppState =
        when (action) {
            is AppLockAction.UpdateAppLock ->
                state.copy(isAppLocked = action.isLocked)
        }
}
