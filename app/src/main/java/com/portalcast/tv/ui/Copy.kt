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
}
