package com.portalcast.tv.ui

/**
 * Words the app shows, each defined once: change one here and every screen follows.
 * (The web app has its own copy: portalcast-webui src/copy.ts.)
 */
object Copy {
    /** The people in titles (actors, directors, writers): the row, its page, search. */
    object Cast {
        const val TITLE = "Cast"
        /** On a title's page: writers and directors too. */
        const val CREW = "Cast & crew"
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
        const val RATE_LIMITED = "Server is rate limiting, retrying…"
        /** The same once it gave up. */
        const val TOO_MANY_REQUESTS = "The server is getting too many requests. Try again in a minute."
        const val REOPENING = "The channel stopped. Trying again…"
        const val KEEPS_STOPPING = "This channel keeps stopping. Try again later."
        const val TRYING_AGAIN = "Trying again…"
        const val TRY_AGAIN = "Try again"
        const val NEXT_EPISODE = "Next episode"
        fun authExpired(code: Int?) = "Stream authorization expired (HTTP $code)"
        fun providerFailed(code: Int) = "Your provider couldn't start this stream (error $code). Try again later."
    }

    /** Discover rows, filters and opening a title (web: copy.ts DISCOVER). */
    object Discover {
        const val RECOMMENDED = "Recommended for you"
        const val WHATS_NEW = "What's new"
        const val CLEAR_FILTERS = "Clear filters"
        const val NO_MATCH = "Nothing matches these filters."
        const val NO_LANGUAGE = "No language"
        fun imdbAtLeast(rating: String) = "IMDb $rating+"
        fun availableVersions(count: Int) = "Available in $count versions. Pick one:"
        fun becauseYouWatched(title: String) = "Because you watched $title"
        fun couldntOpen(title: String) = "Couldn't open \"$title\""
    }

    /** Favourite channels (web: copy.ts FAVORITES). */
    object Favourites {
        const val TITLE = "Favourites"
        const val EMPTY = "No favourites yet. Long-press Center (or press Menu) on a channel to add it."
        /** Holding OK does what the Menu key does, which many remotes lack. */
        const val HINT = "Press OK to watch · Hold OK: favourite"
        fun notSaved(reason: String) = "Couldn't update favourites: $reason"
    }

    /** Going on with a show whose last episode was finished (web: copy.ts CONTINUE). */
    object Continue {
        const val ALL_WATCHED = "You've watched every episode."
        const val NEXT_NOT_FOUND = "Couldn't find the next episode. Try again later."
    }

    /** Sign-in and pairing (web: copy.ts SIGN_IN). */
    object SignIn {
        const val ENTER_BOTH = "Enter your email and password."
        const val WRONG_LOGIN = "Wrong email or password"
        /** After any wrong sign-in (signed up with Google?): it says nothing about the account. */
        const val NO_PASSWORD = "No password? Sign in with the code and your phone."
        const val CANT_SIGN_IN = "Your account can't sign in right now."
        const val TOO_MANY_ATTEMPTS = "Too many attempts, wait 5 minutes"
        const val GENERATING_CODE = "Generating code…"
        const val WAITING_FOR_APPROVAL = "Waiting for approval…"
        const val CODE_EXPIRED = "This code has expired."
        const val GENERATE_NEW_CODE = "Generate new code"
        const val WEB_ACCOUNT = "Use the account you created on the PortalCast web app."
        const val SERVER_ADDRESS = "Enter the address of your PortalCast server. The port is needed unless it runs behind https."
        const val SIGN_OUT = "Sign out"
    }
}
