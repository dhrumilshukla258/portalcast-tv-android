package com.portalcast.tv.ui

/**
 * Words the app shows, each defined once: change one here and every screen follows.
 * (The web app has its own copy: portalcast-webui src/copy.ts.)
 */
object Copy {
    /** The people in titles (actors, directors, writers): the row, its page, search. */
    object Cast {
        const val TITLE = "Cast"
        const val NONE_YET = "No cast to show yet."
        const val NONE_FOUND = "No cast found."
        const val LOAD_FAILED = "Couldn't load the cast."
        const val OLD_SERVER = "This server has no Cast page yet. Update the PortalCast server to get it."
    }

    /** Stream and playback failures shown over the player (the web app shows the same: copy.ts PLAYER_ERRORS). */
    object Player {
        const val CHANNEL_UNAVAILABLE = "This channel isn't available from your provider right now."
        const val TITLE_UNAVAILABLE = "This title isn't available from your provider right now."
        const val NETWORK = "Network error while streaming"
        fun providerFailed(code: Int) = "Your provider couldn't start this stream (error $code). Try again later."
    }

    /** Discover rows, filters and opening a title (web: copy.ts DISCOVER). */
    object Discover {
        const val RECOMMENDED = "Recommended for you"
        const val WHATS_NEW = "What's new"
        const val CLEAR_FILTERS = "Clear filters"
        fun availableVersions(count: Int) = "Available in $count versions. Pick one:"
        fun becauseYouWatched(title: String) = "Because you watched $title"
        fun couldntOpen(title: String) = "Couldn't open \"$title\""
    }

    /** Sign-in and pairing (web: copy.ts SIGN_IN). */
    object SignIn {
        const val ENTER_BOTH = "Enter your email and password."
        const val WRONG_LOGIN = "Wrong email or password"
        const val CANT_SIGN_IN = "Your account can't sign in right now."
        const val TOO_MANY_ATTEMPTS = "Too many attempts, wait 5 minutes"
        const val GENERATING_CODE = "Generating code…"
        const val WAITING_FOR_APPROVAL = "Waiting for approval…"
        const val CODE_EXPIRED = "This code has expired."
        const val GENERATE_NEW_CODE = "Generate new code"
    }
}
