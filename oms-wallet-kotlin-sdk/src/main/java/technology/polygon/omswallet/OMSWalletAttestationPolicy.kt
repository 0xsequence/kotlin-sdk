package technology.polygon.omswallet

/**
 * What must accept the measurement (PCR0) of the enclave that answers sign-in and wallet import.
 */
enum class OMSWalletAttestationPolicy {
    /** The PCR0 is one of the measurements this SDK version ships. The default. */
    Pinned,

    /**
     * The response carries signatures over that PCR0 by enough of the trusted third parties whose
     * keys this SDK version ships: two in Production, one in Staging. Development has none.
     */
    Council,

    /** Each of [Pinned] and [Council]. */
    Both,
}
