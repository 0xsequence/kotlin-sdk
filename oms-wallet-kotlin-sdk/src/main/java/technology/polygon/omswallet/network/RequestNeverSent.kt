package technology.polygon.omswallet.network

/** Suppressed on the failure of a call that never reached the network, so nothing was sent. */
internal class RequestNeverSent : Exception("The request never reached the network")
