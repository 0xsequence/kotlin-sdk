package technology.polygon.omswallet.wallet

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.SocketEffect
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import technology.polygon.omswallet.Network
import technology.polygon.omswallet.OMSWalletAttestationException
import technology.polygon.omswallet.OMSWalletEmailSessionAuth
import technology.polygon.omswallet.OMSWalletErrorCode
import technology.polygon.omswallet.OMSWalletException
import technology.polygon.omswallet.OMSWalletGuestSessionAuth
import technology.polygon.omswallet.OMSWalletRequestException
import technology.polygon.omswallet.OMSWalletSessionChangeEvent
import technology.polygon.omswallet.OMSWalletValidationException
import technology.polygon.omswallet.models.OMSWalletIdentity
import technology.polygon.omswallet.models.SendTransactionRequest
import technology.polygon.omswallet.models.SmartSessionGrant
import technology.polygon.omswallet.models.Wallet
import technology.polygon.omswallet.models.WalletImportPrivateKey
import technology.polygon.omswallet.models.WalletType
import technology.polygon.omswallet.network.OMSWalletHttpClient
import technology.polygon.omswallet.session.OMSWalletSessionSnapshot
import technology.polygon.omswallet.storage.OMSWalletSessionMetadataStore
import technology.polygon.omswallet.storage.PersistedSessionRecord
import java.io.IOException
import java.math.BigInteger
import java.net.ConnectException
import java.net.InetAddress
import java.net.Socket
import java.net.SocketAddress
import java.net.UnknownHostException
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory
import kotlin.concurrent.thread

/** Guest sign-in, re-auth, upgrade and linked accounts against [FakeWaas]. */
class GuestAndLinkedAccountsTest {
    private lateinit var server: MockWebServer
    private lateinit var waas: FakeWaas
    private var clock = 1_800_000_000_000L
    private val mainKey = FakeKeySigner(0x11)
    private val guestKey = FakeKeySigner(0x22)
    private val sessionStore = InMemorySessionStore()
    private val guestStore = InMemoryGuestAccountStore()
    private val events: MutableList<OMSWalletSessionChangeEvent> = Collections.synchronizedList(mutableListOf())

    @Before
    fun setUp() {
        waas = FakeWaas { clock }
        server = MockWebServer()
        server.dispatcher = waas
        server.start()
    }

    @After
    fun tearDown() {
        server.close()
    }

    private fun client(
        attestationCheck: WaasAttestationCheck? = AcceptingAttestationCheck,
        store: OMSWalletSessionMetadataStore = sessionStore,
        deviceClockAheadMillis: Long = 0,
        scheduler: SessionExpiryScheduler = RecordingSessionExpiryScheduler(),
        refreshLauncher: CredentialRefreshLauncher = CredentialRefreshLauncher { block -> thread { runBlocking { block() } } },
        transport: OMSWalletHttpClient = OMSWalletHttpClient(),
        signer: CredentialSigner = mainKey,
        guestRecords: GuestAccountStore = guestStore,
    ): WalletClient =
        WalletClient
            .create(
                publishableKey = "test-publishable-key",
                projectId = "test-project-id",
                environment =
                    server.environment(),
                sessionStore = store,
                oidcRedirectAuthStore = InMemoryOidcRedirectAuthStore(),
                credentialSigner = signer,
                guestCredentialSigner = guestKey,
                guestAccountStore = guestRecords,
                sessionExpiryScheduler = scheduler,
                sessionChangeDispatcher = { it() },
                credentialRefreshLauncher = refreshLauncher,
                now = { clock + deviceClockAheadMillis },
                attestationCheck = attestationCheck,
                transport = transport,
            ).also { it.onSessionChange { event -> events += event } }

    private fun unavailable(): MockResponse = FakeWaas.error("WebrpcServerPanic", -6, 503)

    private val FakeWaas.Request.walletId: String?
        get() = (body["walletId"] as? JsonPrimitive)?.contentOrNull

    private val FakeWaas.Request.walletIds: List<String>
        get() = body["walletIds"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty()

    private suspend fun WalletClient.signInWithEmail(email: String) {
        startEmailAuth(email)
        completeEmailAuth(checkNotNull(this@GuestAndLinkedAccountsTest.waas.sentCodes[email]))
    }

    @Test
    fun guestKeepsItsWalletAcrossSignOutAndAnEmailSignInLeavesTheGuestKeyAlone() =
        runBlocking {
            val client = client()
            val first = client.signInAsGuest().wallet
            val guestId = checkNotNull(guestKey.existingCredentialId())
            assertEquals(OMSWalletGuestSessionAuth, client.session?.auth)
            assertEquals(listOf(waas.deviceIdentity(guestId)), waas.ownersOf(first.id))

            client.signOut()
            client.signInWithEmail("user@example.com")
            assertEquals(guestId, guestKey.existingCredentialId())
            assertNotEquals(guestId, mainKey.existingCredentialId())

            client.signOut()
            val creates = waas.requestsOf("CreateWallet").size
            val again = client.signInAsGuest().wallet
            assertEquals(first.id, again.id)
            assertEquals(creates, waas.requestsOf("CreateWallet").size)
        }

    @Test
    fun aGuestWhoseDeviceClockIsFarAheadReadsItsExpiryWithBackoffInsteadOfInALoop() {
        val scheduler = RecordingSessionExpiryScheduler()
        val refreshes = ArrayDeque<suspend () -> Unit>()

        fun runRefreshes() {
            while (refreshes.isNotEmpty()) refreshes.removeFirst().let { runBlocking { it() } }
        }
        val client =
            client(
                deviceClockAheadMillis = 365L * 24 * 60 * 60 * 1000,
                scheduler = scheduler,
                refreshLauncher = { refreshes.addLast(it) },
            )
        runBlocking { client.signInAsGuest() }

        // By this device's clock every expiry WaaS returns has passed, so the expiry task is due at once.
        repeat(5) {
            scheduler.scheduledTasks.firstOrNull { it.delayMillis == 0L }?.let { it.action() }
            runRefreshes()
        }

        assertEquals(1, waas.requestsOf("GetCredential").size)
        assertEquals(1, waas.requestsOf("CompleteAuth").size)
        assertEquals(listOf(60_000L), scheduler.scheduledTasks.map { it.delayMillis }.filter { it > 0 })

        scheduler.scheduledTasks.single { it.delayMillis > 0 }.action()
        runRefreshes()

        assertEquals(2, waas.requestsOf("GetCredential").size)
        assertEquals(1, waas.requestsOf("CompleteAuth").size)
        assertEquals(listOf(120_000L), scheduler.scheduledTasks.map { it.delayMillis }.filter { it > 0 })
        assertEquals(OMSWalletGuestSessionAuth, client.session?.auth)
    }

    @Test
    fun aLapsedGuestCredentialSignsInAgainWithoutEndingTheSession() =
        runBlocking {
            val client = client()
            val wallet = client.signInAsGuest().wallet
            val guestId = checkNotNull(guestKey.existingCredentialId())
            events.clear()

            waas.expireCredential(guestId)
            clock += 181L * 24 * 60 * 60 * 1000

            client.signMessage(network = Network.AMOY, message = "hello")
            assertEquals(wallet.id, client.activeWallet?.id)
            assertEquals(guestId, guestKey.existingCredentialId())
            assertTrue(events.isNotEmpty())
            assertTrue(events.toString(), events.all { it is OMSWalletSessionChangeEvent.ExpiryUpdated })
        }

    @Test
    fun upgradingAGuestMovesEveryGuestWalletToTheEmailAndSwitchesTheSession() =
        runBlocking {
            val client = client()
            val solana = client.signInAsGuest(WalletType.Solana).wallet
            client.signOut()
            val evm = client.signInAsGuest().wallet
            val guestId = checkNotNull(guestKey.existingCredentialId())

            client.startEmailLink("User@Example.com")
            waas.requireStepUp(guestId)
            client.completeEmailLink(checkNotNull(waas.sentCodes["user@example.com"]))

            val email = waas.emailIdentity("user@example.com")
            assertEquals(listOf(email), waas.ownersOf(evm.id))
            assertEquals(listOf(email), waas.ownersOf(solana.id))
            assertEquals(evm.id, client.activeWallet?.id)
            assertTrue(client.session?.auth is OMSWalletEmailSessionAuth)
            assertNull(guestStore.record)
            // The sign-in right before the upgrade is recent enough, so it is sent once.
            assertEquals(1, waas.requestsOf("LinkAndSwitchAccount").size)

            // The upgraded session is signed by the guest key, which goes with it.
            client.signOut()
            assertNull(guestKey.existingCredentialId())
        }

    @Test
    fun linkingAnEmailKeepsTheSignedInAccountAndUnlinkRemovesIt() =
        runBlocking {
            val client = client()
            client.signInWithEmail("first@example.com")
            val walletId = checkNotNull(client.activeWallet).id

            client.startEmailLink("second@example.com")
            try {
                client.completeEmailLink("000000")
                fail("a wrong code is refused")
            } catch (expected: OMSWalletException) {
            }
            client.completeEmailLink(checkNotNull(waas.sentCodes["second@example.com"]))

            val accounts = client.listAccounts()
            assertEquals(setOf("first@example.com", "second@example.com"), accounts.map { it.identity.subject }.toSet())
            assertTrue(accounts.single { it.isCaller }.identity.subject == "first@example.com")
            assertTrue(client.session?.auth is OMSWalletEmailSessionAuth)

            client.unlinkAccount(OMSWalletIdentity(type = "email", subject = "second@example.com"))
            assertEquals(listOf(waas.emailIdentity("first@example.com")), waas.ownersOf(walletId))
        }

    private val redirectProvider =
        CustomOidcProviderConfig(
            issuer = "https://issuer.example",
            clientId = "client-123",
            authorizationUrl = "https://issuer.example/oauth/authorize",
            providerRedirectUri = "omsclientkotlindemo://auth/callback",
        )

    /** The callback of a redirect link started now, answered later. */
    private suspend fun WalletClient.startRedirectLink(): String {
        val started = startOidcRedirectLink(provider = redirectProvider)
        val state = requireNotNull(queryParams(started.authorizationUrl)["state"])
        return "omsclientkotlindemo://auth/callback?code=code&state=$state"
    }

    @Test
    fun anAccountLinkIsRefusedAfterTheWalletChanged() =
        runBlocking {
            val client = client()
            client.signInWithEmail("first@example.com")
            val linking = checkNotNull(client.activeWallet).id
            val callback = client.startRedirectLink()
            client.startEmailLink("second@example.com")
            val code = checkNotNull(waas.sentCodes["second@example.com"])
            assertNotEquals(linking, client.createWallet(WalletType.Ethereum).wallet.id)

            val failures =
                listOf(
                    runCatching { client.completeEmailLink(code) },
                    runCatching { client.handleOidcRedirectLinkCallback(callback) },
                ).map { it.exceptionOrNull() as OMSWalletException }

            failures.forEach { error ->
                assertEquals(OMSWalletErrorCode.SessionMissing, error.code)
                assertEquals("The active session changed since the link started", error.message)
            }
            assertEquals(emptyList<FakeWaas.Request>(), waas.requestsOf("LinkAccount"))
            // The email link still adds the wallet it was started for.
            client.useWallet(linking)
            client.completeEmailLink(code)
            assertEquals(listOf(listOf(linking)), waas.requestsOf("LinkAccount").map { it.walletIds })
        }

    @Test
    fun aWalletAddedWhileAGuestsEmailLinkIsPendingMovesWithTheGuest() =
        movesEveryWalletAddedWhileTheLinkIsPending {
            startEmailLink("user@example.com")
            suspend { completeEmailLink(code()) }
        }

    @Test
    fun aWalletAddedWhileAGuestsRedirectLinkIsPendingMovesWithTheGuest() =
        movesEveryWalletAddedWhileTheLinkIsPending {
            val callback = startRedirectLink()
            suspend { assertTrue(handleOidcRedirectLinkCallback(callback)) }
        }

    private fun movesEveryWalletAddedWhileTheLinkIsPending(start: suspend WalletClient.() -> (suspend () -> Unit)) =
        runBlocking {
            val client = client()
            val first = client.signInAsGuest().wallet
            val complete = client.start()
            val created = client.createWallet(WalletType.Solana).wallet
            val imported = client.importWallet(WalletImportPrivateKey.Ethereum("0x" + "11".repeat(32))).wallet

            complete()

            val moved = listOf(first, created, imported)
            assertEquals(
                moved.map { it.id }.toSet(),
                waas
                    .requestsOf("LinkAndSwitchAccount")
                    .single()
                    .walletIds
                    .toSet(),
            )
            moved.forEach { assertEquals(waas.ownersOf(first.id), waas.ownersOf(it.id)) }
            assertFalse(client.session?.auth is OMSWalletGuestSessionAuth)
        }

    @Test
    fun aGuestCannotRevokeItsOwnAccess() =
        runBlocking {
            val client = client()
            val wallet = client.signInAsGuest().wallet
            val guestId = checkNotNull(guestKey.existingCredentialId())
            try {
                client.revokeAccess(guestId)
                fail("guest self-revoke is refused")
            } catch (expected: OMSWalletValidationException) {
            }
            assertTrue(waas.requestsOf("RevokeAccess").isEmpty())
            assertEquals(wallet.id, client.activeWallet?.id)
        }

    @Test
    fun deletingTheGuestForgetsItsWalletAndKey() =
        runBlocking {
            val client = client()
            val first = client.signInAsGuest().wallet
            client.deleteGuestAccount()
            assertNull(client.activeWallet)
            assertNull(guestStore.record)
            assertNull(guestKey.existingCredentialId())

            val next = client.signInAsGuest().wallet
            assertNotEquals(first.id, next.id)
        }

    @Test
    fun anUnreachableGuestWalletIsReportedNotReplaced() =
        runBlocking {
            val client = client()
            val wallet = client.signInAsGuest().wallet
            client.signOut()
            waas.reassignWallet(wallet.id, waas.emailIdentity("someone@example.com"))
            val creates = waas.requestsOf("CreateWallet").size

            try {
                client.signInAsGuest()
                fail("an unreachable guest wallet is an error")
            } catch (expected: OMSWalletException) {
                assertEquals(OMSWalletErrorCode.GuestWalletUnreachable, expected.code)
            }
            assertEquals(creates, waas.requestsOf("CreateWallet").size)
            assertNull(client.activeWallet)
            assertNotNull(guestStore.record)
        }

    @Test
    fun aStoredGuestWalletThatWaasReportsGoneIsUnreachable() =
        runBlocking {
            val client = client()
            val wallet = client.signInAsGuest().wallet
            client.signOut()
            waas.removeWallet(wallet.id)

            val failure = runCatching { client.signInAsGuest() }.exceptionOrNull()

            assertEquals(OMSWalletErrorCode.GuestWalletUnreachable, (failure as OMSWalletException).code)
            assertNotNull(guestStore.record)
        }

    @Test
    fun aStoredGuestWalletThatCannotBeReadNowIsARequestErrorAndKeepsTheGuest() =
        runBlocking {
            val client = client()
            val wallet = client.signInAsGuest().wallet
            val guestId = checkNotNull(guestKey.existingCredentialId())
            client.signOut()
            val record = guestStore.record
            waas.overrides["UseWallet"] = { unavailable() }

            val failure = runCatching { client.signInAsGuest() }.exceptionOrNull()

            assertTrue(failure.toString(), failure is OMSWalletRequestException)
            assertEquals(503, (failure as OMSWalletException).status)
            assertEquals(guestId, guestKey.existingCredentialId())
            assertEquals(record, guestStore.record)
            waas.overrides.remove("UseWallet")
            assertEquals(wallet.id, client.signInAsGuest().wallet.id)
        }

    @Test
    fun aGuestLinkFailsAndKeepsTheGuestWhenAnotherWalletCannotBeBound() =
        runBlocking {
            val client = client()
            val solana = client.signInAsGuest(WalletType.Solana).wallet
            client.signOut()
            val evm = client.signInAsGuest().wallet
            val guestId = checkNotNull(guestKey.existingCredentialId())
            val record = guestStore.record
            waas.overrides["UseWallet"] = { request -> if (request.walletId == solana.id) unavailable() else null }

            val failure = runCatching { client.startEmailLink("user@example.com") }.exceptionOrNull()

            assertTrue(failure.toString(), failure is OMSWalletRequestException)
            assertEquals(503, (failure as OMSWalletException).status)
            assertTrue(waas.requestsOf("LinkAndSwitchAccount").isEmpty())
            assertEquals(OMSWalletGuestSessionAuth, client.session?.auth)
            assertEquals(evm.id, client.activeWallet?.id)
            assertEquals(record, guestStore.record)
            assertEquals(guestId, guestKey.existingCredentialId())
            assertEquals(listOf(waas.deviceIdentity(guestId)), waas.ownersOf(solana.id))
        }

    @Test
    fun aGuestLinkLeavesOutAWalletTheGuestNoLongerOwns() =
        runBlocking {
            val client = client()
            val solana = client.signInAsGuest(WalletType.Solana).wallet
            client.signOut()
            val evm = client.signInAsGuest().wallet
            val guestId = checkNotNull(guestKey.existingCredentialId())
            val other = waas.emailIdentity("someone@example.com")
            // Listed at sign-in, but no longer the guest's by the time it is bound.
            waas.overrides["UseWallet"] = { request ->
                if (request.walletId == solana.id) waas.reassignWallet(solana.id, other)
                null
            }

            client.startEmailLink("user@example.com")
            client.completeEmailLink(checkNotNull(waas.sentCodes["user@example.com"]))

            assertTrue(waas.requestsOf("UseWallet").any { it.walletId == solana.id })
            assertEquals(listOf(listOf(evm.id)), waas.requestsOf("LinkAndSwitchAccount").map { it.walletIds })
            assertEquals(listOf(waas.emailIdentity("user@example.com")), waas.ownersOf(evm.id))
            assertEquals(listOf(other), waas.ownersOf(solana.id))
        }

    @Test
    fun aGuestLinkCoversEveryWalletTheGuestOwns() =
        runBlocking {
            val client = client()
            val evm = client.signInAsGuest().wallet
            val created = client.createWallet(WalletType.Solana).wallet
            val imported = client.importWallet(WalletImportPrivateKey.Ethereum("0x" + "11".repeat(32))).wallet
            client.useWallet(evm.id)
            assertEquals(mapOf(WalletType.Ethereum.wireValue to evm.id), guestStore.record?.walletIds)

            client.startEmailLink("user@example.com")
            client.completeEmailLink(checkNotNull(waas.sentCodes["user@example.com"]))

            val linked = waas.requestsOf("LinkAndSwitchAccount").single().walletIds
            assertEquals(setOf(evm.id, created.id, imported.id), linked.toSet())
            val email = waas.emailIdentity("user@example.com")
            listOf(evm, created, imported).forEach { assertEquals(listOf(email), waas.ownersOf(it.id)) }
            assertEquals(evm.id, client.activeWallet?.id)
        }

    @Test
    fun aGuestImportsWithTheGuestKeyAfterAnEarlierAccountSignIn() =
        runBlocking {
            val client = client()
            client.signInWithEmail("user@example.com")
            client.signOut()
            client.signInAsGuest()
            val guestId = checkNotNull(guestKey.existingCredentialId())

            val imported = client.importWallet(WalletImportPrivateKey.Ethereum("0x" + "11".repeat(32))).wallet

            assertEquals(listOf(guestId), waas.requestsOf("GetRecipientKey").map { it.credentialId })
            assertEquals(listOf(guestId), waas.requestsOf("ImportWallet").map { it.credentialId })
            assertEquals(listOf(waas.deviceIdentity(guestId)), waas.ownersOf(imported.id))
            assertEquals(imported.id, client.activeWallet?.id)
        }

    @Test
    fun signInAndImportHandTheEndorsementHeaderToTheAttestationCheck() =
        runBlocking {
            val header = "release=\"v1.4.0\", signatures=()"
            waas.responseHeaders["X-Attestation-Endorsement"] = header
            val checked = mutableListOf<Pair<String, String?>>()
            val client = client(attestationCheck = { _, endorsement, path, _, _, _, _, _ -> checked += path to endorsement })

            client.startEmailAuth("user@example.com")
            client.completeEmailAuth(checkNotNull(waas.sentCodes["user@example.com"]))
            client.importWallet(WalletImportPrivateKey.Ethereum("0x" + "11".repeat(32)))

            assertEquals(
                listOf("CommitVerifier", "CompleteAuth", "CreateWallet", "GetRecipientKey", "ImportWallet"),
                checked.map { it.first.substringAfterLast('/') },
            )
            assertTrue(checked.toString(), checked.all { it.second == header })
        }

    @Test
    fun anAnswerThatIsNotAttestedFailsTheCall() =
        runBlocking {
            var unproven: String? = null
            val client =
                client(
                    attestationCheck = { _, _, path, _, _, _, _, _ ->
                        if (path.substringAfterLast('/') == unproven) throw OMSWalletAttestationException(message = "unproven")
                    },
                )

            suspend fun failsUnproven(
                method: String,
                call: suspend () -> Unit,
            ) {
                unproven = method
                val failure = runCatching { call() }.exceptionOrNull()
                val causes = generateSequence(failure) { it.cause }
                assertTrue("$method: $failure", causes.any { it is OMSWalletAttestationException })
                unproven = null
            }
            client.signInWithEmail("first@example.com")
            val walletId = checkNotNull(client.activeWallet).id
            client.startEmailLink("second@example.com")
            val code = checkNotNull(waas.sentCodes["second@example.com"])

            failsUnproven("ListWallets") { client.listWallets() }
            failsUnproven("UseWallet") { client.useWallet(walletId) }
            failsUnproven("CreateWallet") { client.createWallet(WalletType.Ethereum) }
            failsUnproven("ClaimWallet") { client.claimWallet(walletId) }
            failsUnproven("LinkAccount") { client.completeEmailLink(code) }
            assertEquals(walletId, client.activeWallet?.id)

            client.signOut()
            client.signInAsGuest()
            client.startEmailLink("third@example.com")
            val upgradeCode = checkNotNull(waas.sentCodes["third@example.com"])
            failsUnproven("LinkAndSwitchAccount") { client.completeEmailLink(upgradeCode) }
            assertEquals(OMSWalletGuestSessionAuth, client.session?.auth)
        }

    /** The calls that create a wallet or grant access to one, by the method that does it. */
    private fun writes(
        client: WalletClient,
        walletId: String,
    ): Map<String, suspend () -> Unit> =
        mapOf(
            "CreateWallet" to { client.createWallet(WalletType.Ethereum) },
            "ClaimWallet" to { client.claimWallet(walletId) },
            "ImportWallet" to { client.importWallet(WalletImportPrivateKey.Ethereum("0x" + "11".repeat(32))) },
            "AuthorizeRemoteAccess" to {
                client.authorizeRemoteAccess(
                    credentialId = "credential-1",
                    network = Network.AMOY,
                    grants = listOf(SmartSessionGrant.NativeTransfer(to = "0x" + "11".repeat(20), limit = BigInteger.ONE)),
                    expiresAt = "2099-01-01T00:00:00Z",
                )
            },
        )

    @Test
    fun aWriteThatMayHaveReachedWaasIsAnUnconfirmedOutcome() =
        runBlocking {
            waas.attestsItsAnswers = true
            val client = client(attestationCheck = DocumentRequiringAttestationCheck)
            client.signInWithEmail("user@example.com")
            val walletId = checkNotNull(client.activeWallet).id

            fun attested(answer: MockResponse) =
                answer
                    .newBuilder()
                    .addHeader("x-attestation-document", "document")
                    .build()
            val answers =
                mapOf(
                    "a lost connection" to
                        MockResponse.Builder().onResponseStart(SocketEffect.ShutdownConnection).build(),
                    "a 503" to unavailable(),
                    "a gateway error page" to
                        MockResponse
                            .Builder()
                            .code(502)
                            .body("Bad Gateway")
                            .build(),
                    "an unreadable answer" to attested(MockResponse.Builder().body("not json").build()),
                    "a redirect" to
                        MockResponse
                            .Builder()
                            .code(307)
                            .addHeader("Location", "/elsewhere")
                            .build(),
                    "7206" to attested(FakeWaas.error("PreconditionFailed", 7206, 412)),
                )

            writes(client, walletId).forEach { (method, write) ->
                answers.forEach { (label, answer) ->
                    waas.overrides[method] = { answer }
                    val failure = runCatching { write() }.exceptionOrNull() as? OMSWalletException
                    assertEquals("$method, $label: $failure", OMSWalletErrorCode.WalletOutcomeUnconfirmed, failure?.code)
                    assertEquals("$method, $label", false, failure?.retryable)
                    assertTrue(failure?.message.orEmpty(), failure?.message.orEmpty().startsWith("WaaS may have "))
                }
                waas.overrides[method] = { attested(FakeWaas.error("InvalidRequest", 7200, 400)) }
                val refused = runCatching { write() }.exceptionOrNull() as? OMSWalletException
                assertNotEquals("$method refused", OMSWalletErrorCode.WalletOutcomeUnconfirmed, refused?.code)
                assertNotNull("$method refused", refused)
                // Turned away before WaaS: nothing was done.
                for (status in listOf(403, 429)) {
                    waas.overrides[method] = {
                        MockResponse
                            .Builder()
                            .code(status)
                            .body("<html>denied</html>")
                            .build()
                    }
                    val turnedAway = runCatching { write() }.exceptionOrNull() as? OMSWalletException
                    assertEquals("$method, $status: $turnedAway", OMSWalletErrorCode.RequestFailed, turnedAway?.code)
                    assertEquals("$method, $status", status, turnedAway?.status)
                    assertEquals("$method, $status", status == 429, turnedAway?.retryable)
                }
                waas.overrides.remove(method)
            }
            // A redirect is not followed with the signed headers.
            assertTrue(waas.requestsOf("elsewhere").isEmpty())
        }

    @Test
    fun aWriteThatNeverLeftIsARetryableRequestError() =
        runBlocking {
            // The signed headers are built, then the connection fails: nothing was sent.
            val unreachable =
                listOf(
                    OkHttpClient.Builder().dns { throw UnknownHostException(it) },
                    OkHttpClient.Builder().socketFactory(RefusingSocketFactory),
                )
            client().signInWithEmail("user@example.com")

            unreachable.forEach { builder ->
                val offline = client(transport = OMSWalletHttpClient(builder.build()))
                assertTrue(offline.restorePersistedSession())
                val failures =
                    listOf("CreateWallet", "AuthorizeRemoteAccess").map { method ->
                        runCatching { writes(offline, "wallet-1").getValue(method)() }.exceptionOrNull()
                    }
                failures.forEach { failure ->
                    assertTrue(failure.toString(), failure is OMSWalletRequestException)
                    assertEquals(OMSWalletErrorCode.RequestFailed, (failure as OMSWalletException).code)
                    assertEquals(failure.toString(), true, failure.retryable)
                }
            }
        }

    @Test
    fun aRejectedGuestCredentialFailsTheRequestWhileTheSessionSignsInAgain() =
        runBlocking {
            val client = client()
            val wallet = client.signInAsGuest().wallet
            val guestId = checkNotNull(guestKey.existingCredentialId())
            val signIns = waas.requestsOf("CompleteAuth").size
            events.clear()
            // WaaS ended the credential before the SDK's local expiry; a minute later, so the renewal moves the expiry.
            waas.expireCredential(guestId)
            clock += 60_000

            val failure = runCatching { client.signMessage(network = Network.AMOY, message = "hello") }.exceptionOrNull()

            assertTrue(failure.toString(), failure is OMSWalletRequestException)
            assertEquals(400, (failure as OMSWalletException).status)
            assertEquals(OMSWalletGuestSessionAuth, client.session?.auth)
            val deadline = System.currentTimeMillis() + 5_000
            while (waas.requestsOf("CompleteAuth").size == signIns || events.isEmpty()) {
                check(System.currentTimeMillis() < deadline) { "the guest did not sign in again" }
                Thread.sleep(20)
            }
            client.signMessage(network = Network.AMOY, message = "hello")
            assertEquals(wallet.id, client.activeWallet?.id)
            assertTrue(events.toString(), events.all { it is OMSWalletSessionChangeEvent.ExpiryUpdated })
        }

    @Test
    fun aRevokedGuestCredentialSignsInAgainWithTheGuestKey() =
        runBlocking {
            val client = client()
            val wallet = client.signInAsGuest().wallet
            val guestId = checkNotNull(guestKey.existingCredentialId())
            val signIns = waas.requestsOf("CompleteAuth").size
            events.clear()
            // WaaS revoked the credential: the background expiry read after the next call gets 7207.
            waas.overrides["GetCredential"] = { FakeWaas.error("Unauthorized", 7207, 401) }
            clock += 7L * 60 * 60 * 1000

            client.signMessage(network = Network.AMOY, message = "hello")

            // The new sign-in is done once the wallet is bound again and the expiry published.
            awaitUntil { events.isNotEmpty() }
            waas.overrides.remove("GetCredential")
            assertEquals(OMSWalletGuestSessionAuth, client.session?.auth)
            client.signMessage(network = Network.AMOY, message = "hello")
            assertEquals(wallet.id, client.activeWallet?.id)
            assertEquals(guestId, guestKey.existingCredentialId())
            assertTrue(waas.requestsOf("CompleteAuth").size > signIns)
            assertTrue(events.toString(), events.none { it is OMSWalletSessionChangeEvent.Expired })
        }

    @Test
    fun aGuestExecuteRejectedForItsCredentialIsARequestErrorWithoutTxnId() =
        runBlocking {
            val client = client()
            client.signInAsGuest()
            waas.overrides["PrepareEthereumTransaction"] = {
                MockResponse
                    .Builder()
                    .code(200)
                    .body("""{"txnId":"txn-1","status":"quoted","feeOptions":[],"sponsored":true,"expiresAt":"2099-01-01T00:00:00Z"}""")
                    .build()
            }
            waas.expireCredential(checkNotNull(guestKey.existingCredentialId()))

            val failure =
                runCatching {
                    client.sendTransaction(Network.AMOY, SendTransactionRequest(to = "0x" + "ab".repeat(20), value = BigInteger.ONE))
                }.exceptionOrNull()

            assertTrue(failure.toString(), failure is OMSWalletRequestException)
            assertNull((failure as OMSWalletException).txnId)
            assertEquals(1, waas.requestsOf("Execute").size)
        }

    @Test
    fun aLocallyExpiredGuestWaitsForTheNewSignInAndContinues() =
        runBlocking {
            // An idle expiry well within the session's lifetime cap.
            waas.credentialLifetimeMillis = 10L * 24 * 60 * 60 * 1000
            val client = client()
            client.signInAsGuest()
            val signIns = waas.requestsOf("CompleteAuth").size
            clock += 11L * 24 * 60 * 60 * 1000

            client.signMessage(network = Network.AMOY, message = "hello")

            assertEquals(OMSWalletGuestSessionAuth, client.session?.auth)
            assertEquals(signIns + 1, waas.requestsOf("CompleteAuth").size)
        }

    @Test
    fun aGuestOnADeviceClockFarAheadKeepsSigning() =
        runBlocking {
            // Every expiry WaaS returns is already past by the device clock.
            waas.credentialLifetimeMillis = 10L * 24 * 60 * 60 * 1000
            val client = client(deviceClockAheadMillis = 30L * 24 * 60 * 60 * 1000)
            client.signInAsGuest()

            client.signMessage(network = Network.AMOY, message = "hello")
            // The credential has ended for WaaS too: the guest signs in again and goes on.
            waas.expireCredential(checkNotNull(guestKey.existingCredentialId()))
            client.signMessage(network = Network.AMOY, message = "again")

            assertEquals(OMSWalletGuestSessionAuth, client.session?.auth)
        }

    /** A guest with an email link waiting for its code. */
    private suspend fun guestLinking(store: OMSWalletSessionMetadataStore = sessionStore): Pair<WalletClient, String> {
        val client = client(store = store)
        client.signInAsGuest()
        client.startEmailLink("user@example.com")
        return client to checkNotNull(waas.sentCodes["user@example.com"])
    }

    /** The next LinkAndSwitchAccount is answered as arranged so far, and UseWallet fails from then on. */
    private fun failUseWalletFromTheUpgradeOn() {
        val upgrade = checkNotNull(waas.overrides["LinkAndSwitchAccount"])
        waas.overrides["LinkAndSwitchAccount"] = { request ->
            waas.overrides["UseWallet"] = { unavailable() }
            upgrade(request)
        }
    }

    private suspend fun assertUpgraded(client: WalletClient) {
        assertEquals(OMSWalletEmailSessionAuth(email = "user@example.com"), client.session?.auth)
        assertTrue(sessionStore.load()?.auth is OMSWalletEmailSessionAuth)
        assertNull(guestStore.record)
        assertEquals(listOf("user@example.com"), client.listAccounts().map { it.identity.subject })
    }

    @Test
    fun anUpgradeWhoseAnswerWasLostIsFinished() =
        runBlocking {
            val (client, code) = guestLinking()
            events.clear()
            waas.loseAnswer("LinkAndSwitchAccount")

            client.completeEmailLink(code)

            assertTrue(events.toString(), events.single() is OMSWalletSessionChangeEvent.SignedIn)
            assertUpgraded(client)
        }

    @Test
    fun anUpgradeThatCouldNotBeCheckedIsFinishedWhenTheCodeIsSentAgain() = finishesAnUnsettledUpgrade { it.completeEmailLink(code()) }

    @Test
    fun anUpgradeThatCouldNotBeCheckedIsFinishedWhenTheLinkIsStartedAgain() =
        finishesAnUnsettledUpgrade { it.startEmailLink("user@example.com") }

    private fun code(): String = checkNotNull(waas.sentCodes["user@example.com"])

    private fun finishesAnUnsettledUpgrade(retry: suspend (WalletClient) -> Unit) =
        runBlocking {
            val (client, code) = guestLinking()
            waas.loseAnswer("LinkAndSwitchAccount")
            failUseWalletFromTheUpgradeOn()
            val failure = runCatching { client.completeEmailLink(code) }.exceptionOrNull()
            assertEquals(503, (failure as OMSWalletException).status)
            assertEquals(OMSWalletGuestSessionAuth, client.session?.auth)
            assertNotNull(guestStore.record)
            waas.overrides.remove("UseWallet")
            val signIns = waas.requestsOf("CompleteAuth").size

            retry(client)

            assertUpgraded(client)
            // A guest sign-in would have taken the key back from the account.
            assertEquals(signIns, waas.requestsOf("CompleteAuth").size)
        }

    @Test
    fun anUpgradeThatWasNotCommittedKeepsTheGuestAndTheCode() =
        runBlocking {
            val (client, code) = guestLinking()
            waas.overrides["LinkAndSwitchAccount"] = { unavailable() }
            val failure = runCatching { client.completeEmailLink(code) }.exceptionOrNull()
            assertEquals(503, (failure as OMSWalletException).status)
            assertEquals(OMSWalletGuestSessionAuth, client.session?.auth)
            waas.overrides.remove("LinkAndSwitchAccount")

            client.completeEmailLink(code)

            assertUpgraded(client)
        }

    @Test
    fun anUpgradeLostBeforeARestartReportsTheGuestWalletUnreachable() =
        runBlocking {
            val store = RecordSessionStore()
            val (client, code) = guestLinking(store)
            waas.loseAnswer("LinkAndSwitchAccount")
            failUseWalletFromTheUpgradeOn()
            runCatching { client.completeEmailLink(code) }
            waas.overrides.remove("UseWallet")
            // What was known about the upgrade goes with the process.
            val relaunched = client(store = store)
            assertTrue(relaunched.restorePersistedSession())

            val failure = runCatching { relaunched.startEmailLink("user@example.com") }.exceptionOrNull()

            assertEquals(OMSWalletErrorCode.GuestWalletUnreachable, (failure as OMSWalletException).code)
        }

    @Test
    fun anUpgradeThatCouldNotBeSavedStaysAGuestUntilTheLinkIsTriedAgain() =
        runBlocking {
            var full = false
            val store =
                object : OMSWalletSessionMetadataStore by sessionStore {
                    override fun save(snapshot: OMSWalletSessionSnapshot) {
                        check(!full) { "disk full" }
                        sessionStore.save(snapshot)
                    }
                }
            val (client, code) = guestLinking(store)
            full = true

            val failure = runCatching { client.completeEmailLink(code) }.exceptionOrNull()

            assertEquals(OMSWalletErrorCode.StorageError, (failure as OMSWalletException).code)
            assertEquals(OMSWalletGuestSessionAuth, client.session?.auth)
            assertEquals(OMSWalletGuestSessionAuth, sessionStore.load()?.auth)

            full = false
            client.completeEmailLink(code)
            assertUpgraded(client)
        }

    @Test
    fun anUpgradeWhoseWalletCannotBeBoundStaysTheAccountsAndUseWalletRecovers() =
        runBlocking {
            val (client, code) = guestLinking()
            val walletId = checkNotNull(client.activeWallet).id
            var binds = 0
            waas.overrides["LinkAndSwitchAccount"] = {
                waas.overrides["UseWallet"] = {
                    binds += 1
                    unavailable()
                }
                null
            }
            events.clear()

            val failure = runCatching { client.completeEmailLink(code) }.exceptionOrNull()

            assertEquals(503, (failure as OMSWalletException).status)
            assertEquals(3, binds)
            assertTrue(events.toString(), events.single() is OMSWalletSessionChangeEvent.SignedIn)
            waas.overrides.clear()
            client.useWallet(walletId)
            assertUpgraded(client)
        }

    @Test
    fun aRefusedWalletAfterAnUpgradeDoesNotSignTheGuestInAgain() =
        runBlocking {
            val (client, code) = guestLinking()
            var signIns = 0
            waas.overrides["LinkAndSwitchAccount"] = {
                signIns = waas.requestsOf("CompleteAuth").size
                waas.overrides["UseWallet"] = { FakeWaas.error("Unauthorized", 7207, 401) }
                null
            }

            val failure = runCatching { client.completeEmailLink(code) }.exceptionOrNull()

            assertEquals(401, (failure as OMSWalletException).status)
            assertEquals(signIns, waas.requestsOf("CompleteAuth").size)
            assertEquals(OMSWalletEmailSessionAuth(email = "user@example.com"), client.session?.auth)
        }

    /** A guest whose upgrade lost its answer and could not be checked, committed by WaaS or not. */
    private suspend fun guestWithAnUnsettledUpgrade(committed: Boolean): WalletClient {
        val (client, code) = guestLinking()
        // A day passes between the guest's sign-in and the upgrade, so the upgraded credential ends later.
        waas.overrides["UseWallet"] = {
            clock += 24L * 60 * 60 * 1000
            waas.overrides.remove("UseWallet")
            null
        }
        if (committed) {
            waas.loseAnswer("LinkAndSwitchAccount")
        } else {
            waas.overrides["LinkAndSwitchAccount"] = { unavailable() }
        }
        failUseWalletFromTheUpgradeOn()
        runCatching { client.completeEmailLink(code) }
        assertEquals(OMSWalletGuestSessionAuth, client.session?.auth)
        waas.overrides.clear()
        return client
    }

    /** Past the guest session's lifetime cap, so it signs in again; an upgraded key's credential still runs. */
    private fun passGuestLifetimeCap() {
        clock += (179L * 24 + 1) * 60 * 60 * 1000
    }

    @Test
    fun aGuestSignInAfterAnUnsettledUpgradeContinuesAsTheAccount() =
        runBlocking<Unit> {
            val client = guestWithAnUnsettledUpgrade(committed = true)
            val signIns = waas.requestsOf("CompleteAuth").size
            passGuestLifetimeCap()

            client.signMessage(network = Network.AMOY, message = "hello")

            assertEquals(signIns, waas.requestsOf("CompleteAuth").size)
            assertUpgraded(client)
        }

    @Test
    fun aGuestSignInThatCannotCheckAnUnsettledUpgradeEndsTheSession() =
        runBlocking {
            val client = guestWithAnUnsettledUpgrade(committed = true)
            val signIns = waas.requestsOf("CompleteAuth").size
            waas.overrides["UseWallet"] = { unavailable() }
            passGuestLifetimeCap()

            val failure = runCatching { client.signMessage(network = Network.AMOY, message = "hello") }.exceptionOrNull()

            assertEquals(OMSWalletErrorCode.SessionExpired, (failure as OMSWalletException).code)
            assertNull(client.session)
            assertEquals(signIns, waas.requestsOf("CompleteAuth").size)
            assertNotNull(guestKey.existingCredentialId())
        }

    @Test
    fun aGuestSignsInAgainWhenTheUnsettledUpgradeDidNotHappen() =
        runBlocking {
            val client = guestWithAnUnsettledUpgrade(committed = false)
            val signIns = waas.requestsOf("CompleteAuth").size
            waas.overrides["GetCredential"] = { FakeWaas.error("Unauthorized", 7207, 401) }
            clock += 7L * 60 * 60 * 1000

            // An accepted request reads the credential, whose rejection starts the sign-in.
            client.signMessage(network = Network.AMOY, message = "hello")

            awaitUntil { waas.requestsOf("CompleteAuth").size == signIns + 1 }
            assertEquals(OMSWalletGuestSessionAuth, client.session?.auth)
        }

    @Test
    fun aGuestSignsInAgainWhenTheUnsettledUpgradeFindsItsCredentialEnded() =
        runBlocking {
            val client = guestWithAnUnsettledUpgrade(committed = false)
            val signIns = waas.requestsOf("CompleteAuth").size
            passGuestLifetimeCap()

            client.signMessage(network = Network.AMOY, message = "hello")

            assertEquals(signIns + 1, waas.requestsOf("CompleteAuth").size)
            assertEquals(OMSWalletGuestSessionAuth, client.session?.auth)
        }

    @Test
    fun aGuestSignInBetweenSendingAndEnteringTheCodeStillUpgradesEveryWallet() =
        runBlocking {
            val client = client()
            val first = client.signInAsGuest().wallet
            val second = client.createWallet(WalletType.Solana).wallet
            client.startEmailLink("user@example.com")
            endGuestCredential()
            events.clear()
            runCatching { client.listAccounts() }
            awaitUntil { events.any { it is OMSWalletSessionChangeEvent.ExpiryUpdated } }

            client.completeEmailLink(code())

            val email = waas.emailIdentity("user@example.com")
            listOf(first, second).forEach { assertEquals(listOf(email), waas.ownersOf(it.id)) }
            assertUpgraded(client)
        }

    /** WaaS ends the credential; a minute passes, so the next sign-in moves the expiry. */
    private fun endGuestCredential() {
        waas.expireCredential(checkNotNull(guestKey.existingCredentialId()))
        clock += 60_000
    }

    private fun awaitUntil(condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000
        while (!condition()) {
            check(System.currentTimeMillis() < deadline) { "timed out" }
            Thread.sleep(10)
        }
    }

    /**
     * Holds the next [method] request (for CompleteAuth, the next guest one) until [release], then
     * answers it with [answer], or the fake's rules.
     */
    private inner class HeldRequest(
        answer: MockResponse? = null,
        method: String = "CompleteAuth",
    ) {
        private val reached = CountDownLatch(1)
        private val released = CountDownLatch(1)

        init {
            waas.overrides[method] = { request ->
                val identityType = (request.body["identityType"] as? JsonPrimitive)?.contentOrNull
                if (method == "CompleteAuth" && identityType != "device") {
                    null
                } else {
                    waas.overrides.remove(method)
                    reached.countDown()
                    released.await(5, TimeUnit.SECONDS)
                    answer
                }
            }
        }

        fun await() = assertTrue(reached.await(5, TimeUnit.SECONDS))

        fun release() = released.countDown()
    }

    /** Ends the guest credential and makes a request, so a background sign-in starts. */
    private suspend fun startGuestReauth(client: WalletClient): HeldRequest = startGuestReauth(client, HeldRequest())

    private suspend fun startGuestReauth(
        client: WalletClient,
        held: HeldRequest,
    ): HeldRequest {
        endGuestCredential()
        runCatching { client.listAccounts() }
        held.await()
        return held
    }

    @Test
    fun aWalletSwitchedToWhileTheGuestSignsInAgainIsBoundAndKept() =
        runBlocking<Unit> {
            val client = client()
            val first = client.signInAsGuest().wallet
            client.createWallet(WalletType.Ethereum)
            val held = startGuestReauth(client)
            events.clear()
            // Undispatched, the switch runs until it waits its turn behind the sign-in.
            val switch = async(Dispatchers.IO, CoroutineStart.UNDISPATCHED) { client.useWallet(first.id) }
            held.release()
            switch.await()
            awaitUntil { events.any { it is OMSWalletSessionChangeEvent.ExpiryUpdated } }

            assertEquals(first.id, client.activeWallet?.id)
            assertEquals(first.id, sessionStore.load()?.walletId)
            client.signMessage(network = Network.AMOY, message = "hello")
        }

    @Test
    fun aGuestSignInThatFailsAfterAWalletSwitchEndsTheSession() =
        runBlocking<Unit> {
            val client = client()
            val first = client.signInAsGuest().wallet
            client.createWallet(WalletType.Ethereum)
            val held = startGuestReauth(client, HeldRequest(unavailable()))
            val switch = async(Dispatchers.IO, CoroutineStart.UNDISPATCHED) { runCatching { client.useWallet(first.id) } }

            held.release()
            switch.await()

            awaitUntil { client.session == null }
        }

    @Test
    fun aGuestSignInThatFailsLateDoesNotEndANewerSession() =
        runBlocking {
            val client = client()
            client.signInAsGuest()
            val held = startGuestReauth(client, HeldRequest(unavailable()))
            client.signOut()
            client.signInWithEmail("user@example.com")
            events.clear()

            held.release()
            client.startEmailLink("second@example.com")

            Thread.sleep(200)
            assertTrue(client.session?.auth is OMSWalletEmailSessionAuth)
            assertTrue(events.toString(), events.isEmpty())
        }

    @Test
    fun anUpgradeWaitsForTheGuestSignInInFlight() =
        runBlocking {
            val (client, code) = guestLinking()
            val held = startGuestReauth(client)
            val upgrade = async(Dispatchers.IO) { client.completeEmailLink(code) }
            Thread.sleep(200)

            held.release()
            upgrade.await()

            // Sent once, after the sign-in had bound the wallet again.
            assertEquals(1, waas.requestsOf("LinkAndSwitchAccount").size)
            assertUpgraded(client)
        }

    @Test
    fun anUpgradeWaitingOnAGuestSignInThatFailsIsNotSent() =
        runBlocking {
            val (client, code) = guestLinking()
            val held = startGuestReauth(client, HeldRequest(unavailable()))
            val upgrade = async(Dispatchers.IO) { runCatching { client.completeEmailLink(code) } }
            Thread.sleep(200)

            held.release()

            assertTrue(upgrade.await().isFailure)
            assertNull(client.session)
            assertTrue(waas.requestsOf("LinkAndSwitchAccount").isEmpty())
        }

    @Test
    fun aGuestSignInWaitsForTheUpgradeInFlight() =
        runBlocking {
            val (client, code) = guestLinking()
            val upgraded = checkNotNull(client.activeWallet).id
            val held = HeldRequest(method = "LinkAndSwitchAccount")
            val upgrade = async(Dispatchers.IO) { runCatching { client.completeEmailLink(code) } }
            held.await()
            // Undispatched, the sign-in runs until it waits for the guest key.
            val signIn = async(Dispatchers.IO, CoroutineStart.UNDISPATCHED) { client.signInAsGuest() }

            held.release()

            assertNull(upgrade.await().exceptionOrNull())
            assertNotEquals(upgraded, signIn.await().wallet.id)
            assertEquals(listOf(waas.emailIdentity("user@example.com")), waas.ownersOf(upgraded))
        }

    @Test
    fun aWalletCreatedWhileAGuestIsUpgradedWaitsForTheUpgrade() = addedAfterTheUpgrade { it.createWallet(WalletType.Solana).wallet }

    @Test
    fun aWalletImportedWhileAGuestIsUpgradedWaitsForTheUpgrade() =
        addedAfterTheUpgrade { it.importWallet(WalletImportPrivateKey.Ethereum("0x" + "11".repeat(32))).wallet }

    private fun addedAfterTheUpgrade(add: suspend (WalletClient) -> Wallet) =
        runBlocking {
            val (client, code) = guestLinking()
            val held = HeldRequest(method = "LinkAndSwitchAccount")
            val upgrade = async(Dispatchers.IO) { runCatching { client.completeEmailLink(code) } }
            held.await()
            val added = async(Dispatchers.IO) { add(client) }

            assertNull(withTimeoutOrNull(500) { added.await() })
            held.release()

            assertNull(upgrade.await().exceptionOrNull())
            assertEquals(listOf(waas.emailIdentity("user@example.com")), waas.ownersOf(added.await().id))
        }

    @Test
    fun aSignOutWinsOverAGuestSignInStillWaitingToStart() =
        winsOverAWaitingGuestSignIn { client ->
            client.signOut()
            return@winsOverAWaitingGuestSignIn { assertNull(client.session) }
        }

    @Test
    fun deletingTheGuestWinsOverAGuestSignInStillWaitingToStart() =
        winsOverAWaitingGuestSignIn { client ->
            client.deleteGuestAccount()
            return@winsOverAWaitingGuestSignIn {
                assertNull(client.session)
                assertNull(guestStore.record)
            }
        }

    @Test
    fun anEmailSignInWinsOverAGuestSignInStillWaitingToStart() =
        winsOverAWaitingGuestSignIn { client ->
            client.startEmailAuth("user@example.com")
            return@winsOverAWaitingGuestSignIn {
                client.completeEmailAuth(code())
                assertEquals(OMSWalletEmailSessionAuth(email = "user@example.com"), client.session?.auth)
            }
        }

    /** [request] is made while a second guest sign-in waits for the guest key; it returns what has to hold. */
    private fun winsOverAWaitingGuestSignIn(request: suspend (WalletClient) -> suspend () -> Unit) =
        runBlocking {
            val client = client()
            val held = HeldRequest(method = "CompleteAuth")
            val first = async(Dispatchers.IO) { runCatching { client.signInAsGuest() } }
            held.await()
            // Undispatched, the second sign-in is asked for before [request].
            val waiting = async(Dispatchers.IO, CoroutineStart.UNDISPATCHED) { runCatching { client.signInAsGuest() } }

            val outcome = request(client)
            held.release()

            assertNotNull(first.await().exceptionOrNull())
            assertNotNull(waiting.await().exceptionOrNull())
            outcome()
        }

    @Test
    fun storageKeysAndAttestationAreNotTouchedOnTheCallersThread() =
        runBlocking {
            val caller = Thread.currentThread()
            val onCaller = Collections.synchronizedList(mutableListOf<String>())

            fun record(step: String) {
                if (Thread.currentThread() === caller) onCaller += step
            }
            val client =
                client(
                    attestationCheck = WaasAttestationCheck { _, _, _, _, _, _, _, _ -> record("attestation") },
                    store =
                        object : OMSWalletSessionMetadataStore {
                            override fun load() = sessionStore.load().also { record("session load") }

                            override fun save(snapshot: OMSWalletSessionSnapshot) {
                                record("session save")
                                sessionStore.save(snapshot)
                            }

                            override fun clear() {
                                record("session clear")
                                sessionStore.clear()
                            }
                        },
                    signer =
                        object : CredentialSigner by mainKey {
                            override fun existingCredentialId() = mainKey.existingCredentialId().also { record("key read") }

                            override fun sign(preimage: String) = mainKey.sign(preimage).also { record("key use") }

                            override fun clear() {
                                record("key delete")
                                mainKey.clear()
                            }
                        },
                    guestRecords =
                        object : GuestAccountStore {
                            override fun load() = guestStore.load().also { record("guest load") }

                            override fun save(record: GuestAccountRecord) {
                                record("guest save")
                                guestStore.save(record)
                            }

                            override fun clear() {
                                record("guest clear")
                                guestStore.clear()
                            }
                        },
                )
            // The constructor restores in place, so activeWallet can be read right after it.
            onCaller.clear()

            client.signInWithEmail("user@example.com")
            client.listAccounts()
            client.signInAsGuest()
            client.deleteGuestAccount()

            assertEquals(emptyList<String>(), onCaller.distinct())
        }

    @Test
    fun aClientWithoutAnAttestationCheckRefusesToSignIn() =
        runBlocking {
            val client = client(attestationCheck = null)

            val failure = runCatching { client.signInAsGuest() }.exceptionOrNull()

            assertTrue(failure.toString(), failure is OMSWalletAttestationException)
            assertTrue(waas.requests.isEmpty())
            assertNull(client.activeWallet)
        }

    @Test
    fun aGuestRecordThatCannotBeReadIsAStorageErrorAndCreatesNoWallet() =
        runBlocking {
            val client = client()
            client.signInAsGuest()
            client.signOut()
            val record = guestStore.record
            val creates = waas.requestsOf("CreateWallet").size
            guestStore.loadFailure = IOException("unreadable")

            val failure = runCatching { client.signInAsGuest() }.exceptionOrNull()

            assertEquals(OMSWalletErrorCode.StorageError, (failure as OMSWalletException).code)
            assertNull(client.session)
            assertEquals(creates, waas.requestsOf("CreateWallet").size)
            assertEquals(record, guestStore.record)
        }

    @Test
    fun anEmailSignInWithoutAGuestDoesNotNeedGuestStorage() =
        runBlocking {
            val client = client()
            client.signInWithEmail("user@example.com")
            assertFalse(guestKey.hasCredential())
            assertNull(guestStore.record)
        }

    @Test
    fun aGuestSessionRestoredFromStorageSignsWithTheGuestKey() =
        runBlocking {
            val store = RecordSessionStore()
            val wallet = client(store = store).signInAsGuest().wallet
            val guestId = checkNotNull(guestKey.existingCredentialId())
            // A main key left from an earlier account sign-in must not sign the restored guest session.
            val mainId = mainKey.credentialId()
            assertTrue(checkNotNull(store.record).contains("\"signerSlot\":\"guest\""))

            val relaunched = client(store = store)
            assertTrue(relaunched.restorePersistedSession())
            val before = waas.requests.size
            relaunched.signMessage(network = Network.AMOY, message = "hello")

            assertEquals(OMSWalletGuestSessionAuth, relaunched.session?.auth)
            assertEquals(wallet.id, relaunched.activeWallet?.id)
            // A background credential read after restore may also be signed; every request must use the guest key.
            val signed = synchronized(waas.requests) { waas.requests.drop(before) }
            assertTrue(signed.toString(), signed.any { it.method == "SignMessage" })
            assertEquals(listOf(guestId), signed.map { it.credentialId }.distinct())
            assertNotEquals(guestId, mainId)
        }

    @Test
    fun aStoredGuestSessionForAnotherKeyIsClearedWithoutARequest() =
        runBlocking {
            val store = RecordSessionStore()
            client(store = store).signInAsGuest()
            val storedSigner = checkNotNull(store.load()).signerAddress
            // The guest key was replaced, for example after the Keystore entry was lost.
            guestKey.clear()
            assertNotEquals(storedSigner, guestKey.credentialId())
            val before = waas.requests.size

            val relaunched = client(store = store)

            assertFalse(relaunched.restorePersistedSession())
            assertNull(store.record)
            assertNull(relaunched.session)
            assertEquals(before, waas.requests.size)
        }
}

/** Refuses every connection, as a port nothing listens on does. */
private object RefusingSocketFactory : SocketFactory() {
    override fun createSocket(): Socket =
        object : Socket() {
            override fun connect(
                endpoint: SocketAddress?,
                timeout: Int,
            ): Unit = throw ConnectException("Connection refused")
        }

    override fun createSocket(
        host: String?,
        port: Int,
    ): Socket = throw ConnectException("Connection refused")

    override fun createSocket(
        host: String?,
        port: Int,
        localHost: InetAddress?,
        localPort: Int,
    ): Socket = throw ConnectException("Connection refused")

    override fun createSocket(
        host: InetAddress?,
        port: Int,
    ): Socket = throw ConnectException("Connection refused")

    override fun createSocket(
        address: InetAddress?,
        port: Int,
        localAddress: InetAddress?,
        localPort: Int,
    ): Socket = throw ConnectException("Connection refused")
}

/** Keeps the session as the encoded record, as the Android store does, so a restore decodes it. */
private class RecordSessionStore : OMSWalletSessionMetadataStore {
    var record: String? = null

    override fun load(): OMSWalletSessionSnapshot? = record?.let(PersistedSessionRecord::decode)

    override fun save(snapshot: OMSWalletSessionSnapshot) {
        record = PersistedSessionRecord.encode(snapshot)
    }

    override fun clear() {
        record = null
    }
}

/** A key per sign-in: [clear] drops it and the next [credentialId] makes a new one. */
internal class FakeKeySigner(
    private val tag: Int,
) : CredentialSigner {
    override val signingAlgorithm: WalletSigningAlgorithm = WalletSigningAlgorithm.ECDSA_P256_SHA256
    private var current: String? = null
    private var generation = 0
    private var nonce = 1_700_000_000L

    @Synchronized
    override fun credentialId(): String =
        current ?: run {
            generation += 1
            ("0x04" + "%02x".format(tag).repeat(63) + "%02x".format(generation)).also { current = it }
        }

    @Synchronized
    override fun existingCredentialId(): String? = current

    @Synchronized
    override fun nextNonce(): String = (++nonce).toString()

    override fun sign(preimage: String): String = TEST_SIGNATURE

    @Synchronized
    override fun hasCredential(): Boolean = current != null

    @Synchronized
    override fun clear() {
        current = null
    }
}

internal class InMemoryGuestAccountStore(
    var record: GuestAccountRecord? = null,
) : GuestAccountStore {
    var loadFailure: Throwable? = null

    override fun load(): GuestAccountRecord? {
        loadFailure?.let { throw it }
        return record
    }

    override fun save(record: GuestAccountRecord) {
        this.record = record
    }

    override fun clear() {
        record = null
    }
}
