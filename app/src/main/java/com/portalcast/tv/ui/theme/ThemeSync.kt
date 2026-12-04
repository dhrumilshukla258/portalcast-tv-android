package com.portalcast.tv.ui.theme

import com.portalcast.tv.data.model.Preferences
import com.portalcast.tv.data.repo.AuthRepository
import com.portalcast.tv.data.repo.UserRepository
import com.portalcast.tv.data.store.LocalPrefs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Keeps [AppColors] on the viewer's theme: first the one last used on this TV (so the app opens
 * in it), then the account's `preferences.theme` once signed in (picked on any device; the
 * preferences are fetched once per session and shared with the rest of the app).
 */
class ThemeSync(
    private val prefs: LocalPrefs,
    private val auth: AuthRepository,
    private val users: UserRepository,
) {
    fun start(scope: CoroutineScope) {
        scope.launch {
            ThemeId.of(prefs.theme.first())?.let(AppColors::use)
            auth.session.map { it?.user?.id }.distinctUntilChanged().collect { id ->
                if (id == null) return@collect
                ThemeId.of(users.preferences().getOrNull()?.theme)?.let { apply(it) }
            }
        }
    }

    /** Picked in Settings: shown at once, kept on this TV and saved to the account. */
    fun choose(scope: CoroutineScope, id: ThemeId) {
        AppColors.use(id)
        scope.launch {
            prefs.setTheme(id.key)
            users.updatePreferences(Preferences(theme = id.key))
        }
    }

    private suspend fun apply(id: ThemeId) {
        AppColors.use(id)
        prefs.setTheme(id.key)
    }
}
