package io.github.q1029436821.dexcar.session

/** An ACL disconnect may refresh discovery during the invitation wait. */
internal object AclHandoffKeep {
    fun shouldRefreshInvitation(sessionActive: Boolean, mediaStarted: Boolean, carWifiPresent: Boolean): Boolean =
        sessionActive && !mediaStarted && carWifiPresent
}
